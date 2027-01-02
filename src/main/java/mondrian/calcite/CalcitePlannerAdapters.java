/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2026 Spicule
// All Rights Reserved.
*/
package mondrian.calcite;

import mondrian.olap.Evaluator;
import mondrian.olap.Hierarchy;
import mondrian.olap.Member;
import mondrian.rolap.DefaultTupleConstraint;
import mondrian.rolap.DescendantsConstraint;
import mondrian.rolap.SqlConstraintUtils;
import mondrian.rolap.SqlContextConstraint;
import mondrian.rolap.RolapAggregator;
import mondrian.rolap.RolapAttribute;
import mondrian.rolap.RolapCube;
import mondrian.rolap.RolapCubeDimension;
import mondrian.rolap.RolapCubeLevel;
import mondrian.rolap.RolapEvaluator;
import mondrian.rolap.RolapMeasureGroup;
import mondrian.rolap.RolapMember;
import mondrian.rolap.RolapNativeSet;
import mondrian.rolap.RolapProperty;
import mondrian.rolap.RolapSchema;
import mondrian.rolap.RolapStar;
import mondrian.rolap.StarColumnPredicate;
import mondrian.rolap.StarPredicate;
import mondrian.rolap.agg.AndPredicate;
import mondrian.rolap.agg.GroupingSet;
import mondrian.rolap.agg.GroupingSetsList;
import mondrian.rolap.agg.ListColumnPredicate;
import mondrian.rolap.agg.LiteralColumnPredicate;
import mondrian.rolap.agg.MinusStarPredicate;
import mondrian.rolap.agg.OrPredicate;
import mondrian.rolap.agg.PredicateColumn;
import mondrian.rolap.agg.Segment;
import mondrian.rolap.agg.ValueColumnPredicate;
import mondrian.rolap.sql.CrossJoinArg;
import mondrian.rolap.sql.DescendantsCrossJoinArg;
import mondrian.rolap.sql.MemberListCrossJoinArg;
import mondrian.rolap.sql.TupleConstraint;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Bridge between Mondrian-internal SQL-build contexts (e.g.
 * {@code SqlTupleReader.Target}, cell-request groups) and the
 * backend-neutral {@link PlannerRequest}.
 *
 * <p>Worktree #1 scope: the translation surface here is intentionally
 * minimal. The {@code SqlTupleReader} dispatch wires up the routing seam,
 * but actual translation coverage grows in later worktrees. When a shape
 * cannot be translated, methods throw {@link UnsupportedTranslation}.
 *
 * <p>Under {@code backend=calcite} there is no fallback: the exception
 * propagates to the caller and the query (or test) fails. This is
 * deliberate — once worktree #4 deletes {@code SqlQuery} and the legacy
 * dialects there is no fallback to fall back to, and production deployments
 * cannot silently depend on which shapes the translator happens to cover.
 *
 * <p>The {@link AtomicLong} counters below remain as pure observability:
 * they record the number of shapes that failed translation in this run,
 * for tests to observe (e.g. "translation must have succeeded zero times
 * on this code path") — not as a fallback signal.
 */
public final class CalcitePlannerAdapters {

    private CalcitePlannerAdapters() {}

    private static final AtomicLong UNSUPPORTED_COUNT =
        new AtomicLong();

    /**
     * Per-dispatch-surface unsupported counters. Lets tests assert that
     * e.g. segment-load translation reached coverage while tuple-read is
     * still deferred. The aggregate {@link #UNSUPPORTED_COUNT} stays as a
     * single-number signal.
     */
    private static final AtomicLong SEGMENT_LOAD_UNSUPPORTED_COUNT =
        new AtomicLong();
    private static final AtomicLong TUPLE_READ_UNSUPPORTED_COUNT =
        new AtomicLong();
    private static final AtomicLong CARDINALITY_PROBE_UNSUPPORTED_COUNT =
        new AtomicLong();

    /**
     * Legacy opaque entry-point — always throws
     * {@link UnsupportedTranslation}. Callers that carry typed context
     * should prefer {@link #fromTupleRead(List, TupleConstraint)}.
     *
     * <p>The method exists now so the dispatch in
     * {@code SqlTupleReader.prepareTuples} is wired through a stable seam
     * — flipping translation on for a given shape is a one-file change
     * here, not a re-plumbing of the reader.
     */
    public static PlannerRequest fromTupleRead(Object tupleReadContext) {
        TUPLE_READ_UNSUPPORTED_COUNT.incrementAndGet();
        UNSUPPORTED_COUNT.incrementAndGet();
        throw new UnsupportedTranslation(
            "CalcitePlannerAdapters.fromTupleRead: opaque tuple-read "
            + "context (" + (tupleReadContext == null ? "null"
                : tupleReadContext.getClass().getName()) + ") not "
            + "supported; pass a typed (levels, constraint) pair instead.");
    }

    /**
     * Typed tuple-read entry-point. Worktree-#1 Task E: covers the
     * single-level, single-table member-list shape emitted by Mondrian
     * schema-init:
     * <pre>
     *   select distinct "t"."k" [, "t"."name", "t"."caption"]
     *   from "t" as "t"
     *   order by "t"."k" ASC NULLS LAST
     * </pre>
     *
     * <p>Explicitly rejects — with a message that surfaces in downstream
     * shopping-list reports:
     * <ul>
     *   <li>multi-target crossjoins ({@code levels.size() != 1});</li>
     *   <li>any {@link TupleConstraint} other than
     *       {@link DefaultTupleConstraint} (i.e. SqlConstraint-carrying
     *       filters, context, member-key restrictions);</li>
     *   <li>snowflake hierarchies (key column not on a single
     *       {@link RolapSchema.PhysTable});</li>
     *   <li>composite keys (more than one key column);</li>
     *   <li>parent-child levels (parentAttribute set);</li>
     *   <li>non-real key expressions ({@link RolapSchema.PhysCalcColumn}).</li>
     * </ul>
     *
     * @throws UnsupportedTranslation when the shape is outside the
     *     supported subset.
     */
    public static PlannerRequest fromTupleRead(
        List<RolapCubeLevel> levels, TupleConstraint constraint)
    {
        try {
            return translateTupleRead(levels, constraint);
        } catch (UnsupportedTranslation ex) {
            TUPLE_READ_UNSUPPORTED_COUNT.incrementAndGet();
            UNSUPPORTED_COUNT.incrementAndGet();
            throw ex;
        }
    }

    private static PlannerRequest translateTupleRead(
        List<RolapCubeLevel> levels, TupleConstraint constraint)
    {
        if (levels == null || levels.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: empty levels list");
        }
        // Handles NonEmptyCrossJoinConstraint (Task N),
        // TopCountConstraint (Task O), and FilterConstraint (Task P).
        // We gate by class-name for NECJ to avoid a reverse dependency on
        // RolapNativeCrossJoin; TopCount and Filter dispatch via instanceof
        // on their respective public inner classes.
        if (constraint instanceof RolapNativeSet.SetConstraint) {
            String cls = constraint.getClass().getName();
            boolean isNecj =
                "mondrian.rolap.RolapNativeCrossJoin$NonEmptyCrossJoinConstraint"
                    .equals(cls);
            boolean isTopCount =
                constraint instanceof
                    mondrian.rolap.RolapNativeTopCount.TopCountConstraint;
            boolean isFilter =
                constraint instanceof
                    mondrian.rolap.RolapNativeFilter.FilterConstraint;
            if (isNecj || isTopCount || isFilter) {
                return translateSetConstraintTupleRead(
                    levels, (RolapNativeSet.SetConstraint) constraint);
            }
        }
        if (constraint instanceof DescendantsConstraint) {
            return translateDescendantsConstraintTupleRead(
                levels, (DescendantsConstraint) constraint);
        }
        if (!(constraint instanceof DefaultTupleConstraint)) {
            // SqlContextConstraint with no meaningful slicer (every
            // member is all/default/calculated/measure) collapses to a
            // plain dim enumeration — equivalent to DefaultTupleConstraint.
            // The full slicer-aware translation (fact-join + per-member
            // filters) is the slicer-aware path below.
            if (constraint instanceof SqlContextConstraint) {
                SqlContextConstraint sc = (SqlContextConstraint) constraint;
                // Issue #89: a NON EMPTY read needs the fact join even when
                // the slicer is empty — the join is what filters members
                // down to those that appear in the fact. Legacy keys this
                // off `isJoinRequired() || evaluator.isNonEmpty()`
                // (SqlTupleReader.makeLevelMembersSql). Collapsing such a
                // read to a plain dim enumeration drops the join and
                // silently returns every member (NON EMPTY lost) — for a
                // conformed dimension with a distinct name column this
                // mis-keys members and yields wrong/empty results. Only an
                // empty slicer on a NON-NON-EMPTY read is a true plain
                // enumeration.
                if (isEffectivelyEmptySlicer(sc) && !isNonEmptyRead(sc)) {
                    // fall through to the DefaultTupleConstraint path below
                } else {
                    return translateSqlContextConstraintTupleRead(
                        levels, sc);
                }
            } else {
                throw new UnsupportedTranslation(
                    "fromTupleRead: non-default TupleConstraint not yet "
                    + "supported (got "
                    + (constraint == null
                        ? "null"
                        : constraint.getClass().getName())
                    + ")");
            }
        }
        if (levels.size() > 2) {
            throw new UnsupportedTranslation(
                "fromTupleRead: multi-target crossjoin with >2 targets not "
                + "yet supported (levels.size=" + levels.size() + ")");
        }

        // Pre-validate every target and compute its table binding. An
        // unsupported-shape on any target throws with a composite message
        // that surfaces the offender.
        TargetShape[] shapes = new TargetShape[levels.size()];
        for (int i = 0; i < levels.size(); i++) {
            try {
                shapes[i] = shapeFor(levels.get(i));
            } catch (UnsupportedTranslation ex) {
                if (levels.size() == 1) {
                    throw ex;
                }
                throw new UnsupportedTranslation(
                    "fromTupleRead: target[" + i + "] unsupported — "
                    + ex.getMessage());
            }
        }

        // Root-table is the first target's dim table; any additional
        // targets are added as joins (CROSS when the dim table differs,
        // nothing when they share a table — rare, but snowflake-to-same-
        // base can happen).
        TargetShape first = shapes[0];
        PlannerRequest.Builder b = PlannerRequest.builder(first.tableName);
        Set<String> seen = new LinkedHashSet<>();
        Set<String> crossJoined = new LinkedHashSet<>();
        crossJoined.add(first.tableAlias);

        // Task L: stitch any snowflake chain joins (dim-key-table → leaf)
        // in before target projections so orphan catalog rows get filtered
        // out of DISTINCT member lists. Emitted in request order before
        // the projections so the RelBuilder stack resolves LHS correctly
        // (first edge joins leaf ↔ parent, etc).
        for (PlannerRequest.Join edge : first.dimChain) {
            b.addJoin(edge);
            crossJoined.add(edge.dimTable);
        }
        emitTargetProjections(b, seen, first);
        for (int i = 1; i < shapes.length; i++) {
            TargetShape t = shapes[i];
            if (!crossJoined.contains(t.tableAlias)) {
                b.addJoin(PlannerRequest.Join.cross(t.tableName));
                crossJoined.add(t.tableAlias);
            }
            // Emit this target's snowflake chain too (same reasoning as
            // above). Cross-target chains rarely share edges so dedup by
            // alias is a correctness no-op but keeps the renderer stable.
            for (PlannerRequest.Join edge : t.dimChain) {
                if (crossJoined.add(edge.dimTable)) {
                    b.addJoin(edge);
                }
            }
            emitTargetProjections(b, seen, t);
        }

        b.distinct(true);
        attachParamContext(b);
        return b.build();
    }

    /**
     * Translate a {@link SqlContextConstraint} (slicer-aware tuple read
     * — typically NON EMPTY with pinned context members) into a
     * fact-rooted {@link PlannerRequest}.
     *
     * <p>Output shape: {@code SELECT DISTINCT <dim.key cols>
     * FROM fact JOIN dim ... WHERE <slicer-key equality filters>}.
     *
     * <p>Per-target shape resolution reuses {@link #shapeFor} so
     * snowflake / composite-key / calc-column unwrap behaviours match
     * the other paths. Slicer pinning reuses {@link #addSlicerFilters}.
     * Anything outside the supported subset throws
     * {@link UnsupportedTranslation}.
     */
    private static PlannerRequest translateSqlContextConstraintTupleRead(
        List<RolapCubeLevel> levels, SqlContextConstraint constraint)
    {
        Evaluator evalObj = constraint.getEvaluator();
        if (!(evalObj instanceof RolapEvaluator)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: SqlContextConstraint evaluator is not a "
                + "RolapEvaluator");
        }
        RolapEvaluator evaluator = (RolapEvaluator) evalObj;
        List<RolapMeasureGroup> mgs = constraint.getMeasureGroupList();
        if (mgs == null || mgs.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: SqlContextConstraint has no measure group");
        }
        if (mgs.size() > 1) {
            throw new UnsupportedTranslation(
                "fromTupleRead: SqlContextConstraint spans multiple measure "
                + "groups (got " + mgs.size() + ")");
        }
        RolapStar star = mgs.get(0).getStar();
        RolapStar.Table factTable = star.getFactTable();
        RolapSchema.PhysRelation factRel = factTable.getRelation();
        if (!(factRel instanceof RolapSchema.PhysTable)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: SqlContextConstraint fact table is not a "
                + "PhysTable");
        }
        String factName = ((RolapSchema.PhysTable) factRel).getName();
        PlannerRequest.Builder b = PlannerRequest.builder(factName);
        Set<String> joinedAliases = new LinkedHashSet<>();
        joinedAliases.add(factTable.getAlias());

        // Build per-target shapes (snowflake-aware via shapeFor).
        TargetShape[] shapes = new TargetShape[levels.size()];
        for (int i = 0; i < levels.size(); i++) {
            try {
                shapes[i] = shapeFor(levels.get(i));
            } catch (UnsupportedTranslation ex) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: SqlContextConstraint target[" + i
                    + "] unsupported — " + ex.getMessage());
            }
        }

        // Ensure each target's dim chain is reachable from the fact.
        Set<String> projectedKeys = new LinkedHashSet<>();
        for (int i = 0; i < shapes.length; i++) {
            TargetShape shape = shapes[i];
            for (RolapSchema.PhysRelation rel
                : collectNecjRelations(shape))
            {
                RolapStar.Table relStar = findStarTable(factTable, rel);
                if (relStar == null) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: SqlContextConstraint target[" + i
                        + "] referenced table " + rel.getAlias()
                        + " is not reachable from fact "
                        + factTable.getAlias());
                }
                if (relStar != factTable) {
                    ensureJoinedChain(
                        b, factTable, relStar, joinedAliases);
                }
            }
        }

        // Per-target projections + GROUP BY (mirrors NECJ path).
        for (int i = 0; i < shapes.length; i++) {
            emitNecjTargetProjections(b, projectedKeys, shapes[i]);
        }

        // Slicer pinning: every non-default non-measure context member
        // becomes an equality filter on its level's leaf key column.
        // Pass an empty CrossJoinArg[] so addSlicerFilters doesn't
        // skip any hierarchies (the levels[] entries here aren't
        // CrossJoinArgs).
        addSlicerFilters(
            b, evaluator, factTable, joinedAliases,
            new CrossJoinArg[0]);
        attachParamContext(b);
        return b.build();
    }

    /**
     * Returns true if this {@link SqlContextConstraint} read is NON EMPTY —
     * i.e. its evaluator context requests that members with no fact data be
     * dropped. Mirrors the legacy {@code evaluator.isNonEmpty()} arm of
     * {@code SqlTupleReader.makeLevelMembersSql}: a NON EMPTY read must join
     * to the fact to filter members even when the slicer carries no pinned
     * members, so it cannot be collapsed to a plain dimension enumeration.
     */
    private static boolean isNonEmptyRead(SqlContextConstraint c) {
        Evaluator ev = c.getEvaluator();
        return ev != null && ev.isNonEmpty();
    }

    /**
     * Returns true if the {@link SqlContextConstraint}'s evaluator
     * context carries no meaningful slicer members — every member is
     * a measure, all-member, calculated, or the hierarchy's default
     * (which legacy {@code addContextConstraint} drops silently).
     * In that case the constraint reduces to enumerating the target
     * dimension's members and is equivalent to
     * {@link DefaultTupleConstraint}. Used to opt into the Calcite
     * path for the common "plain WHERE / default slicer" tuple-read
     * shape without taking on the full slicer-aware translation yet.
     */
    private static boolean isEffectivelyEmptySlicer(
        SqlContextConstraint c)
    {
        Evaluator ev = c.getEvaluator();
        if (ev == null) {
            return false;
        }
        Member[] members = ev.getMembers();
        if (members == null) {
            return true;
        }
        for (Member m : members) {
            if (m == null
                || m.isMeasure()
                || m.isAll()
                || m.isCalculated())
            {
                continue;
            }
            Member def = m.getHierarchy().getDefaultMember();
            if (def != null && def.equals(m)) {
                continue;
            }
            return false;
        }
        return true;
    }

    /**
     * Task Q (worktree #2): translate a {@link DescendantsConstraint} into a
     * <em>dim-rooted</em> {@link PlannerRequest}. This is the shape Mondrian
     * emits for the multi-parent hop of {@code Descendants(<member>, <level>)}
     * — {@code SqlMemberSource.getMemberChildren} walks each parent's children
     * in one shot by enumerating all members at the target level whose
     * ancestor chain matches one of the parents.
     *
     * <p>Translation plan:
     * <ul>
     *   <li>Single target level (the descendant-level passed to MDX
     *       {@code Descendants}).</li>
     *   <li>Projections: every ancestor level's attribute keyList, root to
     *       target, deduped by {@code (alias, colName)}. Mirrors legacy
     *       {@code addLevelMemberSql}'s root-down walk so the
     *       {@code SqlTupleReader.Target} column layout can locate each
     *       ancestor's key columns for member building.</li>
     *   <li>Filter: OR-of-AND across parent rows. Columns = the parent
     *       level's attribute keyList (aliased on the target's dim table);
     *       each row carries the corresponding parent's {@code getKeyAsList()}
     *       values. A single-parent single-column parent collapses to an
     *       EQ filter at render time.</li>
     *   <li>DISTINCT + per-target ORDER BY from the existing
     *       level-members machinery.</li>
     * </ul>
     *
     * <p>Unsupported shapes (throw {@link UnsupportedTranslation}):
     * <ul>
     *   <li>Empty parent list (legacy emits {@code FALSE}; not exercised
     *       by the corpus).</li>
     *   <li>Parents at different levels (legacy allows it through
     *       {@code constrainMultiLevelMembers}; this translator requires a
     *       uniform level so the TupleFilter shape is well-defined).</li>
     *   <li>Calculated / all parents (their SQL key shape is not
     *       expressible as a column predicate).</li>
     *   <li>Multi-target crossjoin (level.size() != 1).</li>
     * </ul>
     */
    private static PlannerRequest translateDescendantsConstraintTupleRead(
        List<RolapCubeLevel> levels,
        DescendantsConstraint constraint)
    {
        if (levels.size() != 1) {
            throw new UnsupportedTranslation(
                "fromTupleRead: DescendantsConstraint with multi-target "
                + "crossjoin not yet supported (levels.size="
                + levels.size() + ")");
        }
        List<RolapMember> parents = constraint.getParentMembers();
        if (parents == null || parents.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: DescendantsConstraint with empty "
                + "parentMembers list");
        }
        RolapCubeLevel parentLevel = null;
        for (RolapMember p : parents) {
            if (p == null || p.isCalculated() || p.isAll()) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: DescendantsConstraint parent member "
                    + p + " is null/calculated/all");
            }
            if (!(p.getLevel() instanceof RolapCubeLevel)) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: DescendantsConstraint parent " + p
                    + " level is not a RolapCubeLevel");
            }
            RolapCubeLevel pl = (RolapCubeLevel) p.getLevel();
            if (parentLevel == null) {
                parentLevel = pl;
            } else if (parentLevel != pl) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: DescendantsConstraint parents span "
                    + "multiple levels (" + parentLevel.getUniqueName()
                    + " vs " + pl.getUniqueName() + ")");
            }
        }

        RolapCubeLevel target = levels.get(0);
        TargetShape shape = shapeFor(target);

        // Parents must live in the same hierarchy and on an ancestor level
        // of the target, otherwise the ancestor-key projection doesn't
        // uniquely identify the descendant chain.
        if (parentLevel.getHierarchy() != target.getHierarchy()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: DescendantsConstraint parent hierarchy "
                + parentLevel.getHierarchy().getUniqueName()
                + " does not match target hierarchy "
                + target.getHierarchy().getUniqueName());
        }
        if (parentLevel.getDepth() >= target.getDepth()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: DescendantsConstraint parent level "
                + parentLevel.getUniqueName()
                + " is not an ancestor of target "
                + target.getUniqueName());
        }

        // Parent-level filter columns must live on the target's leaf dim
        // table (shape.tableAlias). This holds for flat dims like Time
        // where Year/Quarter/Month share `time_by_day`; snowflakes break
        // this assumption and would need per-ancestor joins (deferred).
        RolapAttribute parentAttr = parentLevel.getAttribute();
        List<RolapSchema.PhysColumn> parentKeyCols = parentAttr.getKeyList();
        if (parentKeyCols == null || parentKeyCols.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: DescendantsConstraint parent level "
                + parentLevel.getUniqueName() + " has no key columns");
        }
        List<PlannerRequest.Column> filterCols =
            new java.util.ArrayList<>(parentKeyCols.size());
        for (RolapSchema.PhysColumn pc : parentKeyCols) {
            if (!(pc instanceof RolapSchema.PhysRealColumn)) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: DescendantsConstraint parent key "
                    + "column " + pc.getClass().getName() + " is not "
                    + "a PhysRealColumn");
            }
            if (pc.relation == null) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: DescendantsConstraint parent key "
                    + "column " + ((RolapSchema.PhysRealColumn) pc).name
                    + " has null relation");
            }
            // Parent key may live on an ancestor relation in a snowflake
            // (e.g. product_family on product_class while target table
            // is product). The dim chain emitted alongside the
            // TargetShape covers the join; the filter column just needs
            // to reference the actual relation alias.
            filterCols.add(
                new PlannerRequest.Column(
                    pc.relation.getAlias(),
                    ((RolapSchema.PhysRealColumn) pc).name));
        }

        // Build OR-of-AND rows from parent.getKeyAsList(). The list's size
        // must match parentKeyCols.size() for every parent.
        List<List<Object>> rows = new java.util.ArrayList<>(parents.size());
        for (RolapMember p : parents) {
            List<Comparable> keys = p.getKeyAsList();
            if (keys.size() != filterCols.size()) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: DescendantsConstraint parent " + p
                    + " key arity " + keys.size()
                    + " != parent level key arity " + filterCols.size());
            }
            List<Object> row = new java.util.ArrayList<>(keys.size());
            for (Comparable k : keys) {
                row.add(k);
            }
            rows.add(row);
        }

        PlannerRequest.Builder b =
            PlannerRequest.builder(shape.tableName);
        // Task L snowflake chain (flat dims: empty).
        Set<String> crossJoined = new LinkedHashSet<>();
        crossJoined.add(shape.tableAlias);
        for (PlannerRequest.Join edge : shape.dimChain) {
            b.addJoin(edge);
            crossJoined.add(edge.dimTable);
        }

        // Projections: walk from root down to target, emitting each level's
        // attribute keyList (deduped). Mirrors legacy addLevelMemberSql so
        // that ColumnLayout lookups match on the tuple reader side.
        Set<String> seen = new LinkedHashSet<>();
        Set<String> orderedKeys = new LinkedHashSet<>();
        List<? extends RolapCubeLevel> allLevels =
            target.getHierarchy().getLevelList();
        for (int i = 0; i <= target.getDepth(); i++) {
            RolapCubeLevel cur = allLevels.get(i);
            if (cur.isAll()) {
                continue;
            }
            RolapAttribute attr = cur.getAttribute();
            List<RolapSchema.PhysColumn> keyList = attr.getKeyList();
            for (RolapSchema.PhysColumn kc : keyList) {
                // Snowflake: key column may live on an ancestor relation
                // already joined into the chain. Use its actual relation
                // alias instead of forcing the target's leaf alias.
                String kcAlias =
                    kc.relation == null
                        ? shape.tableAlias
                        : kc.relation.getAlias();
                PlannerRequest.Column kp =
                    asProjection(kc, kcAlias, "key");
                if (seen.add(kcAlias + "." + kp.name)) {
                    b.addProjection(kp);
                }
                // Dedup the ORDER BY by TABLE-QUALIFIED name, as the
                // projection above does. Two targets can legitimately
                // project the same column name from different relations —
                // a dimension used twice off aliased copies of one table
                // ("customer" and "customer0" both contributing
                // yearly_income). Keying on the bare name dropped the
                // second target's ORDER BY, so its members came back in
                // whatever order the database felt like: the values were
                // right, the sequence was not.
                if (orderedKeys.add(kp.table + "." + kp.name)) {
                    b.addOrderBy(
                        new PlannerRequest.OrderBy(
                            kp, PlannerRequest.Order.ASC));
                }
            }
        }

        // Filter: TupleFilter lets the renderer choose IN (single col),
        // EQ (single row + single col), or OR-of-AND (multi-col).
        b.addTupleFilter(
            new PlannerRequest.TupleFilter(filterCols, rows));
        b.distinct(true);
        attachParamContext(b);
        return b.build();
    }

    /**
     * Task N (worktree #2): translate a {@link RolapNativeSet.SetConstraint}
     * into a <em>fact-rooted</em> {@link PlannerRequest}. This is the shape
     * Mondrian emits for native {@code NON EMPTY CrossJoin(...)} and its
     * single-arg variant {@code NON EMPTY &lt;level&gt;.members}: the fact
     * table is the FROM root and every referenced dim table hangs off it
     * via an inner equi-join, with a GROUP BY on every projected dim
     * column so the result set enumerates tuples that appear in the fact.
     *
     * <p>Currently handles:
     * <ul>
     *   <li>{@link mondrian.rolap.RolapNativeCrossJoin.NonEmptyCrossJoinConstraint}
     *       — the simplest {@link RolapNativeSet.SetConstraint} subclass,
     *       which carries a {@link CrossJoinArg}[] and uses the context
     *       evaluator's slicer for WHERE constraints.</li>
     *   <li>Per-arg {@link MemberListCrossJoinArg} where every member lives
     *       on the arg's level — emits an EQ filter (single member) or an
     *       IN-list filter (multi-member) on the level's leaf key column.</li>
     *   <li>Per-arg {@link DescendantsCrossJoinArg} with {@code member == null}
     *       (level.members) — contributes projections + joins only, no
     *       additional filters.</li>
     * </ul>
     *
     * <p>Any other {@code CrossJoinArg} subclass — or a
     * {@code MemberListCrossJoinArg} whose members span levels, or a
     * {@code DescendantsCrossJoinArg} rooted at a real member — throws
     * {@link UnsupportedTranslation} with the concrete class name so the
     * shopping-list report surfaces the gap.
     *
     * <p>Slicer contribution: the evaluator's non-all, non-measure members
     * are each translated into an EQ filter on the member's leaf key
     * column. Members with composite keys are rejected (would need
     * TupleFilter semantics that the corpus doesn't exercise yet).
     */
    private static PlannerRequest translateSetConstraintTupleRead(
        List<RolapCubeLevel> levels,
        RolapNativeSet.SetConstraint constraint)
    {
        CrossJoinArg[] args = constraint.getArgs();
        if (args == null || args.length == 0) {
            throw new UnsupportedTranslation(
                "fromTupleRead: SetConstraint with empty CrossJoinArg[]");
        }

        // The `levels` list (from SqlTupleReader) enumerates the target
        // levels; the `args` array includes those plus any extra args that
        // safeToConstrainByOtherAxes pushed in. Extras are filter-only —
        // they constrain the result without contributing a projection.
        // NECJ (NonEmptyCrossJoinFunDef) doesn't push extras in
        // (safeToConstrainByOtherAxes returns false for it), but other
        // SetConstraint subclasses over safe funs do. The first
        // levels.size() args are projection+filter args; the rest are
        // filter-only and handled in a separate loop after the main one.
        if (args.length < levels.size()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: SetConstraint arg count " + args.length
                + " < target level count " + levels.size());
        }

        // Evaluator + measure group — the fact table anchors the whole
        // request. SetConstraint always carries at least one measure group
        // (checkValidContext asserts this); we take the first.
        Object evalObj = constraint.getEvaluator();
        if (!(evalObj instanceof RolapEvaluator)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: SetConstraint evaluator is not a "
                + "RolapEvaluator (got "
                + (evalObj == null ? "null" : evalObj.getClass().getName())
                + ")");
        }
        RolapEvaluator evaluator = (RolapEvaluator) evalObj;
        List<RolapMeasureGroup> mgs = constraint.getMeasureGroupList();
        if (mgs == null || mgs.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: SetConstraint has no measure group "
                + "(virtual cube with no applicable base cube?)");
        }
        // Per-target shape pre-computation (measure-group independent).
        TargetShape[] shapes = new TargetShape[levels.size()];
        for (int i = 0; i < levels.size(); i++) {
            RolapCubeLevel lvl = levels.get(i);
            // All-level targets contribute no projections, no joins,
            // and no filter. The MDX engine pairs each result row with
            // the (All) member implicitly. Leave shapes[i] == null as
            // the "all-level skip" marker.
            if (lvl != null && lvl.isAll()) {
                continue;
            }
            try {
                shapes[i] = shapeFor(lvl);
            } catch (UnsupportedTranslation ex) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: SetConstraint target[" + i
                    + "] unsupported — " + ex.getMessage());
            }
        }

        // Single measure group: one fact-rooted member query. Targets that
        // link to the group's fact join it; targets the group does NOT link
        // (unrelated dimensions — NoLink in the schema) are cross-joined, or
        // enumerated straight off the dim table when no target links the
        // fact. Mirrors legacy generateSelectForLevels' DimensionJoiner.
        if (mgs.size() == 1) {
            return buildSetConstraintArm(
                levels, constraint, args, evaluator, shapes,
                mgs.get(0), true);
        }
        // More than one measure group (a conformed dimension measured across
        // groups): UNION one fact-rooted member query per fully-joining
        // group. Mirrors legacy getFullyJoiningMeasureGroups.
        List<RolapMeasureGroup> joining =
            new java.util.ArrayList<RolapMeasureGroup>();
        for (RolapMeasureGroup mg : mgs) {
            if (measureGroupJoinsAllTargets(mg, shapes)) {
                joining.add(mg);
            }
        }
        if (joining.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: SetConstraint — no measure group joins all "
                + "targets (" + mgs.size() + " candidate groups)");
        }
        if (joining.size() == 1) {
            return buildSetConstraintArm(
                levels, constraint, args, evaluator, shapes,
                joining.get(0), true);
        }
        // Multiple fully-joining groups → UNION. TopCount/Filter carry
        // group-specific sort-measure / HAVING / limit semantics that do
        // not union cleanly; decline those (fall back to legacy) for now.
        boolean isTopCountOrFilter =
            constraint instanceof
                mondrian.rolap.RolapNativeTopCount.TopCountConstraint
            || constraint instanceof
                mondrian.rolap.RolapNativeFilter.FilterConstraint;
        if (isTopCountOrFilter) {
            throw new UnsupportedTranslation(
                "fromTupleRead: multi-measure-group TopCount/Filter tuple "
                + "read not supported (got " + joining.size() + " groups)");
        }
        List<PlannerRequest> arms =
            new java.util.ArrayList<PlannerRequest>(joining.size());
        for (RolapMeasureGroup mg : joining) {
            arms.add(
                buildSetConstraintArm(
                    levels, constraint, args, evaluator, shapes, mg, false));
        }
        // ORDER BY over the union: per-level orderBy + key columns ASC,
        // matching the single-arm ordering (and legacy's union ORDER BY).
        PlannerRequest.Builder ub = PlannerRequest.unionBuilder(arms);
        Set<String> orderSeen = new LinkedHashSet<>();
        for (int i = 0; i < levels.size(); i++) {
            if (shapes[i] == null) {
                continue;
            }
            addNecjOrderBy(ub, orderSeen, shapes[i]);
        }
        return ub.build();
    }

    /**
     * Build the fact-rooted member sub-query for one measure group — the
     * per-arm body of a (possibly UNION-ed) SetConstraint tuple read. When
     * {@code includeOrderBy} is false (a UNION arm) the per-target ORDER BY
     * is left to the enclosing union request.
     */
    private static PlannerRequest buildSetConstraintArm(
        List<RolapCubeLevel> levels,
        RolapNativeSet.SetConstraint constraint,
        CrossJoinArg[] args,
        RolapEvaluator evaluator,
        TargetShape[] shapes,
        RolapMeasureGroup measureGroup,
        boolean includeOrderBy)
    {
        RolapStar star = measureGroup.getStar();
        RolapStar.Table factTable = star.getFactTable();
        RolapSchema.PhysRelation factRel = factTable.getRelation();
        if (!(factRel instanceof RolapSchema.PhysTable)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: fact table is not a PhysTable ("
                + (factRel == null ? "null" : factRel.getClass().getName())
                + ")");
        }

        // Per-target reachability from this group's fact. A target whose
        // dimension does not link to the group (an "unrelated" dimension —
        // NoLink in the schema) is not reachable; legacy enumerates such a
        // dimension without a fact join (cross-join when other targets DO
        // relate; a plain dim read when none do).
        boolean[] reachable = new boolean[shapes.length];
        boolean anyReachable = false;
        for (int i = 0; i < shapes.length; i++) {
            if (shapes[i] == null) {
                continue;
            }
            boolean r = true;
            for (RolapSchema.PhysRelation rel
                : collectNecjRelations(shapes[i]))
            {
                if (findStarTable(factTable, rel) == null) {
                    r = false;
                    break;
                }
            }
            reachable[i] = r;
            anyReachable |= r;
        }

        PlannerRequest.Builder b;
        Set<String> joinedAliases = new LinkedHashSet<>();
        if (anyReachable) {
            // Fact-rooted: related targets join the fact, unrelated targets
            // are cross-joined (cartesian — legacy lists a NoLink dimension
            // in FROM with no join predicate).
            String factName = ((RolapSchema.PhysTable) factRel).getName();
            b = PlannerRequest.builder(factName);
            joinedAliases.add(factTable.getAlias());
            for (int i = 0; i < shapes.length; i++) {
                TargetShape shape = shapes[i];
                if (shape == null) {
                    continue;
                }
                if (reachable[i]) {
                    for (RolapSchema.PhysRelation rel
                        : collectNecjRelations(shape))
                    {
                        RolapStar.Table relStar =
                            findStarTable(factTable, rel);
                        if (relStar != factTable) {
                            ensureJoinedChain(
                                b, factTable, relStar, joinedAliases);
                        }
                    }
                } else {
                    crossJoinUnrelatedDim(b, shape, joinedAliases);
                }
            }
        } else {
            // No target relates to the measure → plain dim enumeration off
            // the first target's table, cross-joining any further targets.
            // A meaningful slicer or filter-only arg can't be honoured
            // without a fact, so decline those (fall back to legacy).
            if (args.length > levels.size()
                || hasMeaningfulSlicer(evaluator))
            {
                throw new UnsupportedTranslation(
                    "fromTupleRead: unrelated-dimension read with a slicer "
                    + "or filter-only arg is not supported");
            }
            TargetShape rootShape = null;
            for (TargetShape s : shapes) {
                if (s != null) {
                    rootShape = s;
                    break;
                }
            }
            if (rootShape == null) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: SetConstraint has no non-all target");
            }
            b = rootShape.tableName.equals(rootShape.tableAlias)
                ? PlannerRequest.builder(rootShape.tableAlias)
                : PlannerRequest.builder(rootShape.tableAlias)
                    .factPhysName(rootShape.tableName);
            joinedAliases.add(rootShape.tableAlias);
            for (PlannerRequest.Join edge : rootShape.dimChain) {
                if (joinedAliases.add(edge.dimTable)) {
                    b.addJoin(edge);
                }
            }
            for (int i = 0; i < shapes.length; i++) {
                TargetShape shape = shapes[i];
                if (shape == null || shape == rootShape) {
                    continue;
                }
                crossJoinUnrelatedDim(b, shape, joinedAliases);
            }
        }

        // Second pass: emit projections + group-by for each target in
        // target order, then apply every CrossJoinArg filter on ITS OWN
        // key column.
        //
        // #122: a CrossJoinArg's predicate MUST bind to the column derived
        // from the arg's own level, never the target's column at the same
        // array index. The `args` array (collected by
        // buildConstraintFromAllAxes / TopCount / Filter) does NOT positionally
        // correspond to the read `levels`: a NON EMPTY crossjoin over
        // crossjoin([Store].[USA],[Product].[Product Name].members) reads the
        // Product target but, under a CUSTOM role where the Product axis arg
        // could not be captured natively, the constraint carries only the
        // Store arg. Pairing args[0] (Store) with levels[0] (Product) by index
        // bound store_country='USA' onto the product_name column
        // (... WHERE "product_name" = 'USA'), so native returned ZERO tuples.
        //
        // Match each arg to a target by level identity: an arg whose level is
        // one of the read targets is that target's projection+filter; any arg
        // with no matching target is filter-only (its dim is joined to the
        // fact and the predicate bound to the arg's own column).
        Set<String> projectedKeys = new LinkedHashSet<>();
        boolean[] argMatchedTarget = new boolean[args.length];
        for (int i = 0; i < levels.size(); i++) {
            TargetShape shape = shapes[i];
            if (shape == null) {
                continue;
            }
            emitNecjTargetProjections(b, projectedKeys, shape);
            // Find the arg (if any) whose level is this target's level, and
            // apply it on THIS target's own shape (column).
            int argIdx = findArgForLevel(args, levels.get(i), argMatchedTarget);
            if (argIdx >= 0) {
                argMatchedTarget[argIdx] = true;
                addCrossJoinArgFilter(b, shape, args[argIdx]);
            }
        }

        // Filter-only args: any arg not matched to a read target contributes a
        // filter (on its own key column) without a projection. This covers
        // both the historical "extras beyond target count" case and the
        // #122 case where an arg's dimension is not among the read targets.
        for (int i = 0; i < args.length; i++) {
            if (argMatchedTarget[i]) {
                continue;
            }
            CrossJoinArg extra = args[i];
            RolapCubeLevel extraLevel = extra.getLevel();
            if (extraLevel == null) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: filter-only arg[" + i
                    + "] has null level (got "
                    + extra.getClass().getName() + ")");
            }
            TargetShape extraShape;
            try {
                extraShape = shapeFor(extraLevel);
            } catch (UnsupportedTranslation ex) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: SetConstraint filter-only arg["
                    + i + "] unsupported — " + ex.getMessage());
            }
            for (RolapSchema.PhysRelation rel
                : collectNecjRelations(extraShape))
            {
                RolapStar.Table relStar = findStarTable(factTable, rel);
                if (relStar == null) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: filter-only arg[" + i + "] "
                        + "referenced table " + rel.getAlias()
                        + " is not reachable from fact "
                        + factTable.getAlias());
                }
                if (relStar != factTable) {
                    ensureJoinedChain(b, factTable, relStar, joinedAliases);
                }
            }
            addCrossJoinArgFilter(b, extraShape, extra);
        }

        // TopCount sort-measure + primary ORDER BY (single-group only;
        // the multi-group path declines TopCount/Filter before reaching
        // here).
        if (constraint instanceof
            mondrian.rolap.RolapNativeTopCount.TopCountConstraint)
        {
            addTopCountOrderByMeasure(
                b,
                (mondrian.rolap.RolapNativeTopCount.TopCountConstraint)
                    constraint);
        }
        if (constraint instanceof
            mondrian.rolap.RolapNativeFilter.FilterConstraint)
        {
            addFilterHaving(
                b,
                (mondrian.rolap.RolapNativeFilter.FilterConstraint)
                    constraint);
        }

        if (includeOrderBy) {
            Set<String> orderedKeys = new LinkedHashSet<>();
            for (int i = 0; i < levels.size(); i++) {
                if (shapes[i] == null) {
                    continue;
                }
                addNecjOrderBy(b, orderedKeys, shapes[i]);
            }
        }

        // Slicer contribution: any non-all, non-measure member in the
        // evaluator context that isn't already pinned by a CrossJoinArg.
        // Only meaningful when fact-rooted; the dim-only (all-unrelated)
        // branch already declined when a meaningful slicer is present.
        if (anyReachable) {
            addSlicerFilters(b, evaluator, factTable, joinedAliases, args);
        }

        return b.build();
    }

    /**
     * Cross-join an unrelated target's dim table(s) into the request — the
     * cartesian FROM-entry legacy emits for a dimension the measure group
     * does not link. The leaf table joins on TRUE (cross join); any
     * snowflake chain among the dim's own tables is preserved.
     */
    private static void crossJoinUnrelatedDim(
        PlannerRequest.Builder b, TargetShape shape, Set<String> joined)
    {
        if (joined.add(shape.tableAlias)) {
            b.addJoin(
                PlannerRequest.Join.cross(shape.tableAlias, shape.tableName));
        }
        for (PlannerRequest.Join edge : shape.dimChain) {
            if (joined.add(edge.dimTable)) {
                b.addJoin(edge);
            }
        }
    }

    /**
     * True if the evaluator carries a meaningful slicer member — a
     * non-measure, non-all, non-calculated, non-default member. Mirrors
     * {@link #isEffectivelyEmptySlicer} for the SetConstraint path.
     */
    private static boolean hasMeaningfulSlicer(RolapEvaluator evaluator) {
        Member[] members = evaluator.getMembers();
        if (members == null) {
            return false;
        }
        for (Member m : members) {
            if (m == null || m.isMeasure() || m.isAll() || m.isCalculated()) {
                continue;
            }
            Member def = m.getHierarchy().getDefaultMember();
            if (def != null && def.equals(m)) {
                continue;
            }
            return true;
        }
        return false;
    }

    /**
     * True if {@code measureGroup}'s fact joins every target dimension —
     * every relation referenced by each non-all target shape is reachable
     * from the group's fact table. Star-table-reachability stand-in for the
     * legacy {@code RolapMeasureGroup.existsLink} (package-private to
     * mondrian.rolap) used by {@code SqlTupleReader.allTargetsJoin}.
     */
    private static boolean measureGroupJoinsAllTargets(
        RolapMeasureGroup measureGroup, TargetShape[] shapes)
    {
        RolapStar.Table factTable = measureGroup.getStar().getFactTable();
        if (!(factTable.getRelation() instanceof RolapSchema.PhysTable)) {
            return false;
        }
        for (TargetShape shape : shapes) {
            if (shape == null) {
                continue;
            }
            for (RolapSchema.PhysRelation rel : collectNecjRelations(shape)) {
                if (findStarTable(factTable, rel) == null) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Task O: translate the TopCount sort-measure expression. Accepts the
     * narrow shape exercised by the goldens — a {@link mondrian.mdx.MemberExpr}
     * whose member is a simple {@link mondrian.rolap.RolapStoredMeasure} with
     * a real {@link mondrian.rolap.RolapSchema.PhysRealColumn} expression and
     * one of {Sum, Count, Min, Max, Avg} as its aggregator. Anything else
     * (calculated measures, level-column expressions, DistinctCount which
     * needs COUNT DISTINCT wiring, non-real columns) throws
     * {@link UnsupportedTranslation} so the shopping-list surface stays
     * honest.
     *
     * <p>Emits:
     * <ol>
     *   <li>A {@link PlannerRequest.Measure} on {@code req.measures}. The
     *       alias is a stable {@code "m0"} — the renderer's post-aggregate
     *       reprojection places this AFTER the group-by columns in request
     *       order so the overall SELECT layout matches legacy's (dim keys
     *       first, then the sort measure).</li>
     *   <li>An {@link PlannerRequest.OrderBy} on that measure alias with
     *       direction taken from {@link RolapNativeTopCount.TopCountConstraint#isAscending()}.
     *       This becomes the primary sort; per-target dim ORDER BYs are
     *       appended afterwards as tiebreakers (matching legacy's order by
     *       measure-direction, then ancestor-ASC, then leaf-key-ASC).</li>
     * </ol>
     */
    private static void addTopCountOrderByMeasure(
        PlannerRequest.Builder b,
        mondrian.rolap.RolapNativeTopCount.TopCountConstraint constraint)
    {
        // Record the row limit on the request so the emitted SQL
        // includes an explicit LIMIT n clause. Relying on
        // Statement.setMaxRows() is not portable: DuckDB JDBC silently
        // ignores it (1.3.1.0 returns getMaxRows()=0 immediately after
        // setMaxRows(n)), so a multi-backend setup would otherwise
        // return the entire result set and produce wrong top-N rows.
        if (constraint.getTopCount() > 0) {
            b.limit(constraint.getTopCount());
        }
        mondrian.olap.Exp orderByExpr = constraint.getOrderByExpr();
        if (orderByExpr == null) {
            // TopCount without an explicit sort expression (2-arg form
            // TopCount(<set>, <count>)). The per-target key ORDER BY
            // emitted by emitNecjTargetProjections plus the LIMIT n
            // recorded above give a deterministic prefix.
            return;
        }
        if (!(orderByExpr instanceof mondrian.mdx.MemberExpr)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: TopCountConstraint orderBy shape "
                + orderByExpr.getClass().getName()
                + " not yet supported (expected MemberExpr)");
        }
        mondrian.olap.Member member =
            ((mondrian.mdx.MemberExpr) orderByExpr).getMember();
        // Calculated measure with a simple `[A] <op> [B]` formula
        // (both stored measures, same fact table): emit an arithmetic
        // measure that combines them and ORDER BY its alias. By
        // SUM linearity SUM(a) - SUM(b) == SUM(a - b) so the
        // arithExpr (which renders as agg(a <op> b)) gives the
        // same ordering.
        if (member instanceof mondrian.rolap.RolapCalculatedMember
            && !(member instanceof mondrian.rolap.RolapStoredMeasure))
        {
            PlannerRequest.ArithExpr ae = calcMeasureArithExpr(
                (mondrian.rolap.RolapCalculatedMember) member);
            if (ae != null) {
                String calcAlias = "m_calc0";
                b.addMeasure(
                    new PlannerRequest.Measure(
                        PlannerRequest.AggFn.SUM,
                        new PlannerRequest.Column(null, calcAlias),
                        calcAlias,
                        false, null, null, ae));
                b.addOrderBy(
                    new PlannerRequest.OrderBy(
                        new PlannerRequest.Column(null, calcAlias),
                        constraint.isAscending()
                            ? PlannerRequest.Order.ASC
                            : PlannerRequest.Order.DESC));
                return;
            }
        }
        if (!(member instanceof mondrian.rolap.RolapStoredMeasure)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: TopCountConstraint orderBy member "
                + (member == null ? "null" : member.getClass().getName())
                + " is not a RolapStoredMeasure (calculated measures and "
                + "level columns not yet supported)");
        }
        mondrian.rolap.RolapStoredMeasure measure =
            (mondrian.rolap.RolapStoredMeasure) member;
        RolapSchema.PhysColumn expr = measure.getExpr();
        if (!(expr instanceof RolapSchema.PhysRealColumn)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: TopCountConstraint measure expression "
                + (expr == null ? "null" : expr.getClass().getName())
                + " is not a real column");
        }
        PlannerRequest.AggFn fn =
            aggFnFor(measure.getAggregator());
        if (fn == null) {
            throw new UnsupportedTranslation(
                "fromTupleRead: TopCountConstraint aggregator "
                + measure.getAggregator().getName()
                + " not yet supported");
        }
        String tableAlias =
            expr.relation == null ? null : expr.relation.getAlias();
        String colName = ((RolapSchema.PhysRealColumn) expr).name;
        String alias = "m0";
        boolean distinct =
            measure.getAggregator() == RolapAggregator.DistinctCount;
        b.addMeasure(
            new PlannerRequest.Measure(
                fn,
                new PlannerRequest.Column(tableAlias, colName),
                alias,
                distinct));
        b.addOrderBy(
            new PlannerRequest.OrderBy(
                new PlannerRequest.Column(null, alias),
                constraint.isAscending()
                    ? PlannerRequest.Order.ASC
                    : PlannerRequest.Order.DESC));
    }

    /**
     * Task P: translate a {@link mondrian.rolap.RolapNativeFilter.FilterConstraint}'s
     * filter expression into a {@link PlannerRequest.Having} predicate.
     *
     * <p>Narrow supported shape — the full corpus exercises exactly this:
     * a {@link mondrian.mdx.ResolvedFunCall} whose {@link mondrian.olap.FunDef}
     * name is one of {@code >, <, >=, <=, =, <>} (the infix binary
     * comparators), with two args:
     * <ol>
     *   <li>A {@link mondrian.mdx.MemberExpr} resolving to a
     *       {@link mondrian.rolap.RolapStoredMeasure} with a real
     *       {@link mondrian.rolap.RolapSchema.PhysRealColumn} expression
     *       and one of {Sum, Count, Min, Max, Avg, DistinctCount} as its
     *       aggregator — same constraints as the TopCount sort-measure
     *       translator (Task O).</li>
     *   <li>A {@link mondrian.olap.Literal} whose value is a {@link Number}.</li>
     * </ol>
     *
     * <p>Richer MDX filter predicates — compound boolean ({@code AND},
     * {@code OR}, {@code NOT}), arithmetic on either side, {@code IsEmpty},
     * calculated measures, two-measure comparisons — throw
     * {@link UnsupportedTranslation} with the offending expression's
     * concrete class name so the shopping-list surface stays honest.
     */
    private static void addFilterHaving(
        PlannerRequest.Builder b,
        mondrian.rolap.RolapNativeFilter.FilterConstraint constraint)
    {
        mondrian.olap.Exp filterExpr = constraint.getFilterExpr();
        if (filterExpr == null) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint has no filter expression");
        }
        // Mondrian wraps `(expr)` in a ResolvedFunCall with op name '()'.
        // Unwrap any number of nested parens so the inner comparison is
        // reachable. Filter([Set], (([X] > 5))) parses as ()-((>)).
        // Track whether we've seen a 'NOT' on the way down so the final
        // comparison can be inverted via Comparison.invert().
        boolean negate = false;
        while (filterExpr instanceof mondrian.mdx.ResolvedFunCall) {
            mondrian.mdx.ResolvedFunCall rfc =
                (mondrian.mdx.ResolvedFunCall) filterExpr;
            String op = rfc.getFunDef().getName();
            if ("()".equals(op) && rfc.getArgs().length == 1) {
                filterExpr = rfc.getArgs()[0];
                continue;
            }
            if ("NOT".equalsIgnoreCase(op) && rfc.getArgs().length == 1) {
                negate = !negate;
                filterExpr = rfc.getArgs()[0];
                continue;
            }
            break;
        }
        if (!(filterExpr instanceof mondrian.mdx.ResolvedFunCall)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint filter expression "
                + filterExpr.getClass().getName()
                + " not yet supported (expected ResolvedFunCall binary "
                + "comparison)");
        }
        mondrian.mdx.ResolvedFunCall call =
            (mondrian.mdx.ResolvedFunCall) filterExpr;
        String opName = call.getFunDef().getName();
        // IsEmpty(measure) — unary; semantically "measure IS NULL".
        // The NOT-unwrap above already inverted via `negate`, so
        // NOT IsEmpty(measure) becomes IS_NOT_NULL.
        if ("IsEmpty".equalsIgnoreCase(opName)
            && call.getArgs().length == 1)
        {
            mondrian.olap.Exp[] argsIE = call.getArgs();
            if (!(argsIE[0] instanceof mondrian.mdx.MemberExpr)) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: FilterConstraint IsEmpty arg shape "
                    + argsIE[0].getClass().getName()
                    + " not yet supported (expected MemberExpr)");
            }
            mondrian.olap.Member memberIE =
                ((mondrian.mdx.MemberExpr) argsIE[0]).getMember();
            if (!(memberIE instanceof mondrian.rolap.RolapStoredMeasure)) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: FilterConstraint IsEmpty arg member "
                    + (memberIE == null
                        ? "null"
                        : memberIE.getClass().getName())
                    + " is not a RolapStoredMeasure");
            }
            mondrian.rolap.RolapStoredMeasure measureIE =
                (mondrian.rolap.RolapStoredMeasure) memberIE;
            RolapSchema.PhysColumn exprIE = measureIE.getExpr();
            if (!(exprIE instanceof RolapSchema.PhysRealColumn)) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: FilterConstraint IsEmpty measure "
                    + "expression "
                    + (exprIE == null
                        ? "null"
                        : exprIE.getClass().getName())
                    + " is not a real column");
            }
            PlannerRequest.AggFn fnIE = aggFnFor(measureIE.getAggregator());
            if (fnIE == null) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: FilterConstraint IsEmpty aggregator "
                    + measureIE.getAggregator().getName()
                    + " not yet supported");
            }
            String tableAliasIE = exprIE.relation == null
                ? null
                : exprIE.relation.getAlias();
            String colNameIE = ((RolapSchema.PhysRealColumn) exprIE).name;
            boolean distinctIE =
                measureIE.getAggregator() == RolapAggregator.DistinctCount;
            PlannerRequest.Measure havingMeasureIE =
                new PlannerRequest.Measure(
                    fnIE,
                    new PlannerRequest.Column(tableAliasIE, colNameIE),
                    "h0",
                    distinctIE);
            b.addHaving(
                new PlannerRequest.Having(
                    havingMeasureIE,
                    negate
                        ? PlannerRequest.Comparison.IS_NOT_NULL
                        : PlannerRequest.Comparison.IS_NULL,
                    Boolean.TRUE));
            return;
        }
        PlannerRequest.Comparison cmp = comparisonFor(opName);
        if (cmp == null) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint operator '" + opName
                + "' not yet supported (expected one of >, <, >=, <=, "
                + "=, <>)");
        }
        if (negate) {
            cmp = invertComparison(cmp);
        }
        mondrian.olap.Exp[] args = call.getArgs();
        if (args.length != 2) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint '" + opName
                + "' arity " + args.length + " not yet supported "
                + "(expected 2)");
        }
        // If the comparison is literal-vs-measure (e.g. 5 > [Measure]),
        // swap operands and invert the comparison so the downstream
        // measure-on-lhs path takes over.
        if (args[0] instanceof mondrian.olap.Literal
            && args[1] instanceof mondrian.mdx.MemberExpr)
        {
            mondrian.olap.Exp tmp = args[0];
            args = new mondrian.olap.Exp[] { args[1], tmp };
            cmp = invertComparisonOperands(cmp);
        }
        // Constant-vs-constant filter (e.g. 1=1 or 1=0): evaluate at
        // translation time. True → no filter; false → universalFalse.
        if (args[0] instanceof mondrian.olap.Literal
            && args[1] instanceof mondrian.olap.Literal)
        {
            Object lhsLit = ((mondrian.olap.Literal) args[0]).getValue();
            Object rhsLit = ((mondrian.olap.Literal) args[1]).getValue();
            Boolean result = evalConstantComparison(cmp, lhsLit, rhsLit);
            if (result == null) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: FilterConstraint constant-vs-constant "
                    + "with non-comparable literals (lhs=" + lhsLit
                    + ", rhs=" + rhsLit + ")");
            }
            if (!result) {
                b.universalFalse(true);
            }
            // result==true → no filter contribution; existing query
            // already enumerates the set.
            return;
        }
        // Left side: measure reference.
        if (!(args[0] instanceof mondrian.mdx.MemberExpr)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint lhs shape "
                + args[0].getClass().getName()
                + " not yet supported (expected MemberExpr over a "
                + "stored measure)");
        }
        mondrian.olap.Member member =
            ((mondrian.mdx.MemberExpr) args[0]).getMember();
        if (!(member instanceof mondrian.rolap.RolapStoredMeasure)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint lhs member "
                + (member == null ? "null" : member.getClass().getName())
                + " is not a RolapStoredMeasure (calculated measures not "
                + "yet supported)");
        }
        mondrian.rolap.RolapStoredMeasure measure =
            (mondrian.rolap.RolapStoredMeasure) member;
        RolapSchema.PhysColumn expr = measure.getExpr();
        if (!(expr instanceof RolapSchema.PhysRealColumn)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint lhs measure expression "
                + (expr == null ? "null" : expr.getClass().getName())
                + " is not a real column");
        }
        PlannerRequest.AggFn fn = aggFnFor(measure.getAggregator());
        if (fn == null) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint lhs aggregator "
                + measure.getAggregator().getName() + " not yet supported");
        }

        // Right side: numeric literal.
        if (!(args[1] instanceof mondrian.olap.Literal)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint rhs shape "
                + args[1].getClass().getName()
                + " not yet supported (expected numeric Literal)");
        }
        Object litValue = ((mondrian.olap.Literal) args[1]).getValue();
        if (!(litValue instanceof Number)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: FilterConstraint rhs literal value "
                + (litValue == null ? "null" : litValue.getClass().getName())
                + " is not a Number");
        }

        String tableAlias =
            expr.relation == null ? null : expr.relation.getAlias();
        String colName = ((RolapSchema.PhysRealColumn) expr).name;
        boolean distinct =
            measure.getAggregator() == RolapAggregator.DistinctCount;
        PlannerRequest.Measure havingMeasure =
            new PlannerRequest.Measure(
                fn,
                new PlannerRequest.Column(tableAlias, colName),
                "h0",
                distinct);
        b.addHaving(new PlannerRequest.Having(havingMeasure, cmp, litValue));
    }

    private static PlannerRequest.Comparison invertComparison(
        PlannerRequest.Comparison c)
    {
        switch (c) {
        case GT: return PlannerRequest.Comparison.LE;
        case LT: return PlannerRequest.Comparison.GE;
        case GE: return PlannerRequest.Comparison.LT;
        case LE: return PlannerRequest.Comparison.GT;
        case EQ: return PlannerRequest.Comparison.NE;
        case NE: return PlannerRequest.Comparison.EQ;
        default:
            throw new IllegalStateException("unhandled comparison " + c);
        }
    }

    /** Evaluate a constant-vs-constant comparison at translation time.
     *  Returns null if the operands cannot be compared (incompatible
     *  types or non-Comparable). */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Boolean evalConstantComparison(
        PlannerRequest.Comparison cmp, Object lhs, Object rhs)
    {
        if (lhs == null || rhs == null) {
            // SQL NULL semantics: any comparison is NULL/UNKNOWN, which
            // filters out everything. Treat as FALSE.
            return cmp == PlannerRequest.Comparison.NE;
        }
        // Promote numeric literals to BigDecimal for cross-type compare.
        if (lhs instanceof Number && rhs instanceof Number) {
            java.math.BigDecimal a =
                new java.math.BigDecimal(lhs.toString());
            java.math.BigDecimal r =
                new java.math.BigDecimal(rhs.toString());
            int c = a.compareTo(r);
            return applyCompareResult(cmp, c);
        }
        if (lhs instanceof Comparable && lhs.getClass() == rhs.getClass()) {
            int c = ((Comparable) lhs).compareTo(rhs);
            return applyCompareResult(cmp, c);
        }
        return null;
    }

    private static Boolean applyCompareResult(
        PlannerRequest.Comparison cmp, int c)
    {
        switch (cmp) {
        case GT: return c > 0;
        case LT: return c < 0;
        case GE: return c >= 0;
        case LE: return c <= 0;
        case EQ: return c == 0;
        case NE: return c != 0;
        default: return null;
        }
    }

    /** Mirror a comparison around operand swap: GT↔LT, GE↔LE, EQ/NE
     *  unchanged. Used by the FilterConstraint lhs-literal swap. */
    private static PlannerRequest.Comparison invertComparisonOperands(
        PlannerRequest.Comparison c)
    {
        switch (c) {
        case GT: return PlannerRequest.Comparison.LT;
        case LT: return PlannerRequest.Comparison.GT;
        case GE: return PlannerRequest.Comparison.LE;
        case LE: return PlannerRequest.Comparison.GE;
        case EQ: return PlannerRequest.Comparison.EQ;
        case NE: return PlannerRequest.Comparison.NE;
        default:
            throw new IllegalStateException("unhandled comparison " + c);
        }
    }

    private static PlannerRequest.Comparison comparisonFor(String op) {
        if (">".equals(op)) {
            return PlannerRequest.Comparison.GT;
        }
        if ("<".equals(op)) {
            return PlannerRequest.Comparison.LT;
        }
        if (">=".equals(op)) {
            return PlannerRequest.Comparison.GE;
        }
        if ("<=".equals(op)) {
            return PlannerRequest.Comparison.LE;
        }
        if ("=".equals(op)) {
            return PlannerRequest.Comparison.EQ;
        }
        if ("<>".equals(op)) {
            return PlannerRequest.Comparison.NE;
        }
        return null;
    }

    private static PlannerRequest.AggFn aggFnFor(RolapAggregator agg) {
        if (agg == RolapAggregator.Sum) {
            return PlannerRequest.AggFn.SUM;
        }
        if (agg == RolapAggregator.Count
            || agg == RolapAggregator.DistinctCount)
        {
            return PlannerRequest.AggFn.COUNT;
        }
        if (agg == RolapAggregator.Min) {
            return PlannerRequest.AggFn.MIN;
        }
        if (agg == RolapAggregator.Max) {
            return PlannerRequest.AggFn.MAX;
        }
        if (agg == RolapAggregator.Avg) {
            return PlannerRequest.AggFn.AVG;
        }
        return null;
    }

    /**
     * NECJ variant of {@link #emitTargetProjections}: mirrors the legacy
     * {@code SqlTupleReader.addLevelMemberSql} outer loop, which walks
     * every non-all level in the target's hierarchy from the root down to
     * (and including) the target level. At each level it emits the
     * attribute's key columns, then name, then caption — as both
     * projections <em>and</em> GROUP BY entries. No ORDER BY. The
     * resulting SELECT-list column count matches the
     * {@link mondrian.rolap.LevelColumnLayout} the reader built from the
     * same walk, so positional lookup at row-read time still lands on
     * the right column.
     */
    private static void emitNecjTargetProjections(
        PlannerRequest.Builder b, Set<String> seen, TargetShape t)
    {
        RolapCubeLevel leaf = t.level;
        List<? extends RolapCubeLevel> hierarchyLevels =
            leaf.getHierarchy().getLevelList();
        int leafDepth = leaf.getDepth();
        for (int i = 0; i <= leafDepth; i++) {
            RolapCubeLevel currLevel = hierarchyLevels.get(i);
            if (currLevel.isAll()) {
                continue;
            }
            RolapAttribute attr = currLevel.getAttribute();
            // Parent-child level: project the parent-attribute key columns
            // (e.g. supervisor_id) ahead of the level's own columns so the
            // reader can rebuild the recursive hierarchy. Legacy emits these
            // first (SELECT supervisor_id, employee_id, full_name FROM ...).
            RolapAttribute parentAttr = currLevel.getParentAttribute();
            if (parentAttr != null) {
                for (RolapSchema.PhysColumn pkc : parentAttr.getKeyList()) {
                    emitNecjProjection(b, seen, pkc, "parent-key");
                }
            }
            // The column's table alias comes from the column's own
            // relation — on a snowflake like Product→Product_Class each
            // level's key may live on a different table (product_class
            // for family/department/category/subcategory, product for
            // brand_name/product_name/product_id).
            //
            // Order mirrors legacy addLevelMemberSql per-level emission:
            // (1) explicit orderBy columns, (2) keyList, (3) nameExp,
            // (4) captionExp — all with dedup. For a single-key level
            // where orderBy defaults to the nameExp column, the nameExp
            // ends up *before* the key column in the SELECT list (e.g.
            // [Product Name] emits product_name before product_id),
            // matching legacy's cell-set column layout. Composite-key
            // levels are different: the ancestor keys have already been
            // emitted at their own level in this walk, so order-by for
            // the leaf composite level simply dedups.
            for (RolapSchema.PhysColumn o : attr.getOrderByList()) {
                emitNecjProjection(b, seen, o, "order-by");
            }
            for (RolapSchema.PhysColumn kc : attr.getKeyList()) {
                emitNecjProjection(b, seen, kc, "key");
            }
            RolapSchema.PhysColumn nameExp = attr.getNameExp();
            if (nameExp != null) {
                emitNecjProjection(b, seen, nameExp, "name");
            }
            RolapSchema.PhysColumn captionExp = attr.getCaptionExp();
            if (captionExp != null) {
                emitNecjProjection(b, seen, captionExp, "caption");
            }
            // Level properties: legacy emits each explicit property's key
            // column into the SELECT list (see SqlTupleReader
            // .addLevelMemberSql's getExplicitProperties loop). Emit them
            // here so the projection's cardinality matches the
            // LevelColumnLayout built by the reader — without them the
            // JDBC result has fewer columns than the layout expects and
            // row-read throws "types cardinality != column count".
            for (RolapProperty property : attr.getExplicitProperties()) {
                // Legacy assumes single-column key for property attributes.
                if (property.getAttribute().getKeyList().size() != 1) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: SetConstraint property "
                        + property + " has composite key");
                }
                RolapSchema.PhysColumn propCol =
                    property.getAttribute().getKeyList().get(0);
                emitNecjProjection(b, seen, propCol, "property");
            }
        }
    }

    /**
     * Collects every {@link RolapSchema.PhysRelation} referenced by a
     * NECJ target's hierarchy walk (all non-all levels from root to leaf,
     * every attribute's keyList / orderByList / nameExp / captionExp /
     * explicit property key columns).
     * Used to ensure every such table is joined to the request before
     * any projection references its columns.
     */
    private static Set<RolapSchema.PhysRelation> collectNecjRelations(
        TargetShape t)
    {
        Set<RolapSchema.PhysRelation> out = new LinkedHashSet<>();
        RolapCubeLevel leaf = t.level;
        List<? extends RolapCubeLevel> hierarchyLevels =
            leaf.getHierarchy().getLevelList();
        int leafDepth = leaf.getDepth();
        for (int i = 0; i <= leafDepth; i++) {
            RolapCubeLevel currLevel = hierarchyLevels.get(i);
            if (currLevel.isAll()) {
                continue;
            }
            RolapAttribute attr = currLevel.getAttribute();
            RolapAttribute parentAttr = currLevel.getParentAttribute();
            if (parentAttr != null) {
                addRelationIfReal(out, parentAttr.getKeyList());
            }
            addRelationIfReal(out, attr.getKeyList());
            addRelationIfReal(out, attr.getOrderByList());
            RolapSchema.PhysColumn nameExp = attr.getNameExp();
            if (nameExp != null) {
                addRelationIfReal(out,
                    java.util.Collections.singletonList(nameExp));
            }
            RolapSchema.PhysColumn captionExp = attr.getCaptionExp();
            if (captionExp != null) {
                addRelationIfReal(out,
                    java.util.Collections.singletonList(captionExp));
            }
            for (RolapProperty property : attr.getExplicitProperties()) {
                if (property.getAttribute().getKeyList().size() == 1) {
                    addRelationIfReal(out, property.getAttribute().getKeyList());
                }
            }
        }
        return out;
    }

    private static void addRelationIfReal(
        Set<RolapSchema.PhysRelation> out, List<RolapSchema.PhysColumn> cols)
    {
        for (RolapSchema.PhysColumn c : cols) {
            if (c.relation != null) {
                out.add(c.relation);
            }
        }
    }

    /**
     * Emits an ORDER BY ... ASC NULLS LAST clause on the target's key
     * columns (parent-to-leaf, including every ancestor level's keys),
     * deduped across targets by {@code (tableAlias, name)}. Legacy's
     * NECJ SQL has no explicit ORDER BY, relying on HSQLDB's natural
     * row order for the specific FROM/WHERE shape it emits. Calcite
     * rewrites the plan to a different join topology, so the DB's
     * "natural" order changes — we have to pin the axis order
     * explicitly so the tuple reader returns members in the same
     * sequence the legacy reader did.
     */
    private static void addNecjOrderBy(
        PlannerRequest.Builder b, Set<String> seen, TargetShape t)
    {
        RolapCubeLevel leaf = t.level;
        List<? extends RolapCubeLevel> hierarchyLevels =
            leaf.getHierarchy().getLevelList();
        int leafDepth = leaf.getDepth();
        for (int i = 0; i <= leafDepth; i++) {
            RolapCubeLevel currLevel = hierarchyLevels.get(i);
            if (currLevel.isAll()) {
                continue;
            }
            RolapAttribute attr = currLevel.getAttribute();
            // Parent-child: order by the parent-attribute key first
            // (matching legacy: ORDER BY supervisor_id, employee_id).
            RolapAttribute parentAttr = currLevel.getParentAttribute();
            if (parentAttr != null) {
                for (RolapSchema.PhysColumn pkc : parentAttr.getKeyList()) {
                    addNecjOrderByColumn(b, seen, pkc);
                }
            }
            // Emit per-level ORDER BY in the same relative order as the
            // per-level SELECT list: orderByList (name column by default for
            // simple attributes) first, then keyList. For composite-key
            // levels where orderBy == last key component, the dedup set
            // collapses duplicates. This reproduces the axis sequence that
            // legacy's tuple reader produces from HSQLDB's natural order:
            // alphabetical by ancestor keys, then by leaf name column
            // (e.g. [Product Name] sorts by product_name not product_id).
            for (RolapSchema.PhysColumn o : attr.getOrderByList()) {
                addNecjOrderByColumn(b, seen, o);
            }
            for (RolapSchema.PhysColumn kc : attr.getKeyList()) {
                addNecjOrderByColumn(b, seen, kc);
            }
        }
    }

    private static void addNecjOrderByColumn(
        PlannerRequest.Builder b, Set<String> seen, RolapSchema.PhysColumn c)
    {
        RolapSchema.PhysColumn effective = unwrapToRealColumn(c);
        if (!(effective instanceof RolapSchema.PhysRealColumn)) {
            return;
        }
        String tableAlias =
            effective.relation == null ? null : effective.relation.getAlias();
        String colName = ((RolapSchema.PhysRealColumn) effective).name;
        String tag = tableAlias + "." + colName;
        if (seen.add(tag)) {
            b.addOrderBy(
                new PlannerRequest.OrderBy(
                    new PlannerRequest.Column(tableAlias, colName),
                    PlannerRequest.Order.ASC));
        }
    }

    private static void emitNecjProjection(
        PlannerRequest.Builder b,
        Set<String> seen,
        RolapSchema.PhysColumn col,
        String role)
    {
        RolapSchema.PhysColumn effective = unwrapToRealColumn(col);
        if (!(effective instanceof RolapSchema.PhysRealColumn)) {
            String shape = "";
            if (col instanceof RolapSchema.PhysCalcColumn) {
                try {
                    shape = " [sql=" + col.toSql() + "]";
                } catch (RuntimeException ignored) {
                    // best-effort
                }
            }
            throw new UnsupportedTranslation(
                "fromTupleRead: SetConstraint " + role
                + " column is non-real (" + col.getClass().getName() + ")"
                + shape);
        }
        String tableAlias =
            effective.relation == null ? null : effective.relation.getAlias();
        PlannerRequest.Column projection = new PlannerRequest.Column(
            tableAlias, ((RolapSchema.PhysRealColumn) effective).name);
        String tag = tableAlias + "." + projection.name;
        if (seen.add(tag)) {
            b.addProjection(projection);
            b.addGroupBy(projection);
        }
    }

    /**
     * Finds the index of the (first not-yet-matched) CrossJoinArg whose level
     * is {@code targetLevel}, or -1 if none.
     *
     * <p>#122: the arg→target pairing must be by level identity, not by array
     * index — {@code args} (collected across all axes / by TopCount / Filter)
     * does not positionally correspond to the read {@code levels}. Binding an
     * arg's member value to the wrong target's key column produces
     * wrong/empty results (e.g. a Store-country value landing on the
     * product_name column under a CUSTOM-access role).
     */
    private static int findArgForLevel(
        CrossJoinArg[] args,
        RolapCubeLevel targetLevel,
        boolean[] alreadyMatched)
    {
        if (targetLevel == null) {
            return -1;
        }
        for (int i = 0; i < args.length; i++) {
            if (alreadyMatched[i]) {
                continue;
            }
            RolapCubeLevel argLevel = args[i].getLevel();
            if (argLevel != null && argLevel.equals(targetLevel)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * Emit WHERE contribution for a single {@link CrossJoinArg}. Supports
     * {@link MemberListCrossJoinArg} (EQ / IN on the level's leaf key) and
     * {@link DescendantsCrossJoinArg} with null member (no filter). Every
     * other shape throws {@link UnsupportedTranslation}.
     */
    private static void addCrossJoinArgFilter(
        PlannerRequest.Builder b, TargetShape shape, CrossJoinArg arg)
    {
        if (arg instanceof DescendantsCrossJoinArg) {
            List<RolapMember> members = arg.getMembers();
            if (members == null || members.isEmpty()) {
                // Level.members — no additional filter.
                return;
            }
            // Descendants of one or more real members: constrain the
            // ancestor level's key columns to each member's key. All
            // members must share a single ancestor level (Mondrian
            // emits separate args otherwise) so the column set is
            // fixed. The ancestor's relation must already be joined
            // — shapeFor() walks parent-level keyLists so the chain
            // covers ancestor relations.
            // Drop all-members (Descendants(All, level) = every row at
            // level — no additional filter needed). Calculated/null
            // members still throw so the shopping-list surfaces them.
            List<RolapMember> realMembers =
                new java.util.ArrayList<>(members.size());
            for (RolapMember m : members) {
                if (m == null || m.isCalculated()) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: DescendantsCrossJoinArg contains "
                        + "calc/null member " + m);
                }
                if (m.isAll()) {
                    continue;
                }
                realMembers.add(m);
            }
            if (realMembers.isEmpty()) {
                // Every member was the All-member → no filter.
                return;
            }
            RolapCubeLevel ancLevel = null;
            for (RolapMember m : realMembers) {
                if (!(m.getLevel() instanceof RolapCubeLevel)) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: DescendantsCrossJoinArg member "
                        + m + " level is not a RolapCubeLevel");
                }
                RolapCubeLevel ml = (RolapCubeLevel) m.getLevel();
                if (ancLevel == null) {
                    ancLevel = ml;
                } else if (ancLevel != ml) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: DescendantsCrossJoinArg members "
                        + "span multiple ancestor levels ("
                        + ancLevel.getUniqueName() + " vs "
                        + ml.getUniqueName() + ")");
                }
            }
            // Switch reference to realMembers for the downstream filter
            // emission so the all-member is excluded.
            members = realMembers;
            // Ancestor level = (All) → "descendants of All" is every row
            // at the target level. No filter needed. Check isAll() AND
            // depth == 0 — synthetic (All) levels in some schemas have
            // attribute levelType != ALL even though they're functionally
            // the root.
            if (ancLevel.isAll() || ancLevel.getDepth() == 0) {
                return;
            }
            List<RolapSchema.PhysColumn> ancKeyList =
                ancLevel.getAttribute().getKeyList();
            if (ancKeyList.isEmpty()) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: DescendantsCrossJoinArg ancestor level "
                    + ancLevel.getUniqueName() + " has no key columns");
            }
            for (RolapSchema.PhysColumn kc : ancKeyList) {
                if (!(kc instanceof RolapSchema.PhysRealColumn)) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: DescendantsCrossJoinArg ancestor "
                        + "key column is non-real ("
                        + kc.getClass().getName() + ")");
                }
            }
            if (ancKeyList.size() == 1) {
                RolapSchema.PhysColumn leaf = ancKeyList.get(0);
                PlannerRequest.Column col = new PlannerRequest.Column(
                    leaf.relation == null
                        ? shape.tableAlias
                        : leaf.relation.getAlias(),
                    ((RolapSchema.PhysRealColumn) leaf).name);
                List<Object> values =
                    new java.util.ArrayList<>(members.size());
                for (RolapMember m : members) {
                    values.add(memberKeyLiteral(m));
                }
                if (values.size() == 1) {
                    b.addFilter(
                        new PlannerRequest.Filter(col, values.get(0)));
                } else {
                    b.addFilter(
                        new PlannerRequest.Filter(
                            col, PlannerRequest.Operator.IN, values));
                }
            } else {
                // Composite ancestor key → TupleFilter
                List<PlannerRequest.Column> cols =
                    new java.util.ArrayList<>(ancKeyList.size());
                for (RolapSchema.PhysColumn kc : ancKeyList) {
                    cols.add(new PlannerRequest.Column(
                        kc.relation == null
                            ? shape.tableAlias
                            : kc.relation.getAlias(),
                        ((RolapSchema.PhysRealColumn) kc).name));
                }
                List<List<Object>> rows =
                    new java.util.ArrayList<>(members.size());
                for (RolapMember m : members) {
                    List<Comparable> keyParts = m.getKeyAsList();
                    if (keyParts.size() != ancKeyList.size()) {
                        throw new UnsupportedTranslation(
                            "fromTupleRead: DescendantsCrossJoinArg member "
                            + m + " key arity " + keyParts.size()
                            + " != ancestor keyList arity "
                            + ancKeyList.size());
                    }
                    List<Object> row =
                        new java.util.ArrayList<>(keyParts.size());
                    for (Object v : keyParts) {
                        row.add(unwrapSqlNull(v));
                    }
                    rows.add(row);
                }
                b.addTupleFilter(
                    new PlannerRequest.TupleFilter(cols, rows));
            }
            return;
        }
        if (arg instanceof MemberListCrossJoinArg) {
            // The arg may EXCLUDE its members (MDX `Not In`, `Except`)
            // rather than select them. Emitting the member list as a plain
            // IN-list in that case returns precisely the rows the query
            // asked to leave out — the complement of the right answer,
            // silently — so the predicate is negated instead. This is
            // translated here rather than declined: an UnsupportedTranslation
            // falls back to the legacy SQL generator, which is exactly what
            // the Calcite path exists to avoid (a dialect legacy cannot
            // generate for would simply fail).
            addMemberListFilter(
                b, shape, arg.getMembers(),
                ((MemberListCrossJoinArg) arg).isExclude());
            return;
        }
        throw new UnsupportedTranslation(
            "fromTupleRead: unsupported CrossJoinArg subclass "
            + arg.getClass().getName());
    }

    /**
     * Emit WHERE contribution for a list of members of one level.
     */
    private static void addMemberListFilter(
        PlannerRequest.Builder b,
        TargetShape shape,
        List<RolapMember> members,
        final boolean exclude)
    {
        {
            if (members == null || members.isEmpty()) {
                if (exclude) {
                    // Excluding nothing excludes nothing — no restriction.
                    return;
                }
                // Mondrian treats this as a hard-coded FALSE predicate.
                b.universalFalse(true);
                return;
            }
            // Every member must live on the arg's level. The leaf key
            // column(s) are what we filter on. Single-key levels emit
            // a simple IN-list; composite-key levels emit a TupleFilter
            // (OR-of-AND across each member's per-column key values).
            List<RolapSchema.PhysColumn> keyList =
                shape.attribute.getKeyList();
            for (RolapSchema.PhysColumn kc : keyList) {
                if (!(kc instanceof RolapSchema.PhysRealColumn)) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: MemberListCrossJoinArg key column "
                        + "is non-real ("
                        + kc.getClass().getName() + ")");
                }
            }
            for (RolapMember m : members) {
                if (m.isCalculated() || m.isAll()) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: MemberListCrossJoinArg contains "
                        + "calc/all member " + m);
                }
            }
            if (keyList.size() == 1) {
                PlannerRequest.Column col = new PlannerRequest.Column(
                    keyList.get(0).relation == null
                        ? shape.tableAlias
                        : keyList.get(0).relation.getAlias(),
                    ((RolapSchema.PhysRealColumn) keyList.get(0)).name);
                List<Object> values =
                    new java.util.ArrayList<>(members.size());
                for (RolapMember m : members) {
                    values.add(memberKeyLiteral(m));
                }
                if (exclude) {
                    b.addTupleFilter(
                        negatedTupleFilter(
                            java.util.Collections.singletonList(col),
                            values));
                } else if (values.size() == 1) {
                    b.addFilter(
                        new PlannerRequest.Filter(col, values.get(0)));
                } else {
                    b.addFilter(
                        new PlannerRequest.Filter(
                            col, PlannerRequest.Operator.IN, values));
                }
            } else {
                // Composite key → TupleFilter (OR-of-AND). Each member
                // provides a key list via getKeyAsList(); when length
                // matches keyList every column gets a value, when length
                // is 1 (single-value key on a composite-key level) we
                // filter only on the leaf-most column (the parent
                // context constrains the ancestor columns through the
                // slicer / outer evaluator).
                List<RolapMember> compositeMembers =
                    new java.util.ArrayList<>();
                List<RolapMember> leafOnlyMembers =
                    new java.util.ArrayList<>();
                for (RolapMember m : members) {
                    List<Comparable> ka = m.getKeyAsList();
                    if (ka.size() == keyList.size()) {
                        compositeMembers.add(m);
                    } else if (ka.size() == 1) {
                        leafOnlyMembers.add(m);
                    } else {
                        throw new UnsupportedTranslation(
                            "fromTupleRead: MemberListCrossJoinArg member "
                            + m + " key arity " + ka.size()
                            + " is neither 1 nor keyList arity "
                            + keyList.size());
                    }
                }
                if (!compositeMembers.isEmpty()) {
                    List<PlannerRequest.Column> cols =
                        new java.util.ArrayList<>(keyList.size());
                    for (RolapSchema.PhysColumn kc : keyList) {
                        cols.add(new PlannerRequest.Column(
                            kc.relation == null
                                ? shape.tableAlias
                                : kc.relation.getAlias(),
                            ((RolapSchema.PhysRealColumn) kc).name));
                    }
                    List<List<Object>> rows =
                        new java.util.ArrayList<>(compositeMembers.size());
                    for (RolapMember m : compositeMembers) {
                        List<Comparable> keyParts = m.getKeyAsList();
                        List<Object> row =
                            new java.util.ArrayList<>(keyParts.size());
                        for (Object v : keyParts) {
                            row.add(unwrapSqlNull(v));
                        }
                        rows.add(row);
                    }
                    b.addTupleFilter(
                        new PlannerRequest.TupleFilter(
                            cols, rows, exclude));
                }
                if (!leafOnlyMembers.isEmpty()) {
                    RolapSchema.PhysColumn leaf =
                        keyList.get(keyList.size() - 1);
                    PlannerRequest.Column col = new PlannerRequest.Column(
                        leaf.relation == null
                            ? shape.tableAlias
                            : leaf.relation.getAlias(),
                        ((RolapSchema.PhysRealColumn) leaf).name);
                    List<Object> values =
                        new java.util.ArrayList<>(leafOnlyMembers.size());
                    for (RolapMember m : leafOnlyMembers) {
                        values.add(unwrapSqlNull(m.getKey()));
                    }
                    if (exclude) {
                        b.addTupleFilter(
                            negatedTupleFilter(
                                java.util.Collections.singletonList(col),
                                values));
                    } else if (values.size() == 1) {
                        b.addFilter(
                            new PlannerRequest.Filter(col, values.get(0)));
                    } else {
                        b.addFilter(
                            new PlannerRequest.Filter(
                                col, PlannerRequest.Operator.IN, values));
                    }
                }
            }
        }
    }

    /**
     * A single-column NEGATED {@link PlannerRequest.TupleFilter} — "keep the
     * rows whose {@code col} is none of {@code values}". Single-column
     * exclusion goes through TupleFilter rather than
     * {@link PlannerRequest.Filter} because Filter has no negated form and
     * the renderer already handles a one-column TupleFilter.
     */
    private static PlannerRequest.TupleFilter negatedTupleFilter(
        List<PlannerRequest.Column> cols, List<Object> values)
    {
        List<List<Object>> rows = new java.util.ArrayList<>(values.size());
        for (Object v : values) {
            rows.add(java.util.Collections.singletonList(v));
        }
        return new PlannerRequest.TupleFilter(cols, rows, true);
    }

    /** Extract a member's leaf key as a filter literal. Rejects composite
     *  keys (List values) since those need TupleFilter semantics. */
    private static Object memberKeyLiteral(RolapMember m) {
        Object key = m.getKey();
        if (key instanceof List) {
            throw new UnsupportedTranslation(
                "fromTupleRead: composite member key not yet supported "
                + "(member=" + m + ")");
        }
        return unwrapSqlNull(key);
    }

    /**
     * Translates Mondrian's {@code RolapUtil.sqlNullValue} sentinel
     * (a non-null {@code RolapUtilComparable} instance representing a
     * SQL NULL key) into Java {@code null} so Calcite's RexBuilder can
     * emit a NULL literal rather than choking on an unknown class.
     */
    private static Object unwrapSqlNull(Object v) {
        return v == mondrian.rolap.RolapUtil.sqlNullValue ? null : v;
    }

    /**
     * Slicer-driven WHERE: for every evaluator non-all, non-measure member
     * not already pinned by a CrossJoinArg, emit an EQ filter on the
     * member's leaf key column. Joins the member's dim chain into the
     * request first if not already present.
     */
    private static void addSlicerFilters(
        PlannerRequest.Builder b,
        RolapEvaluator evaluator,
        RolapStar.Table factTable,
        Set<String> joinedAliases,
        CrossJoinArg[] args)
    {
        // Hierarchies already pinned by CJ args — don't re-emit a filter
        // for a member the arg already constrained.
        Set<Object> argHierarchies = new LinkedHashSet<>();
        for (CrossJoinArg a : args) {
            if (a.getLevel() != null) {
                argHierarchies.add(a.getLevel().getHierarchy());
            }
        }
        // saiku#1665: hierarchies carrying a compound (multi-position)
        // slicer contribute NO filter, exactly as legacy
        // SqlConstraintUtils.removeMultiPositionSlicerMembers does. The
        // evaluator context holds only the last member of the slicer set
        // ([Time].[1998] for WHERE {[Time].[1997],[Time].[1998]}), so
        // pinning it would restrict the read to one position of the
        // slicer — and where that position has no fact rows, a NON EMPTY
        // axis came back empty. The fact join still filters the read; the
        // rolled-up cells then drive NON EMPTY pruning. Note the read's
        // cache key (SqlContextConstraint's ctor) is likewise built with
        // these members removed, so emitting a narrower filter here would
        // also bleed across slicer sets that share a key.
        Set<Hierarchy> multiPositionSlicer =
            SqlConstraintUtils.multiPositionSlicerHierarchies(evaluator);
        addRoleFilters(b, evaluator, factTable, joinedAliases);
        RolapMember[] members = evaluator.getNonAllMembers();
        for (RolapMember m : members) {
            if (m.isMeasure() || m.isAll() || m.isCalculated()) {
                continue;
            }
            if (argHierarchies.contains(m.getHierarchy())
                || multiPositionSlicer.contains(m.getHierarchy()))
            {
                continue;
            }
            // Mirror legacy removeCalculatedAndDefaultMembers: a member
            // that is the hierarchy's default (outside the measures
            // hierarchy) does not contribute a filter. Example: the Sales
            // cube's Time dimension defaults to [Time].[1997] for the
            // first loaded year; legacy's addContextConstraint drops it
            // silently and the NECJ SQL has no WHERE on "the_year".
            Member defaultMember = m.getHierarchy().getDefaultMember();
            if (defaultMember != null && defaultMember.equals(m)) {
                continue;
            }
            RolapCubeLevel memLevel;
            if (!(m.getLevel() instanceof RolapCubeLevel)) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: slicer member " + m
                    + " level is not a RolapCubeLevel");
            }
            memLevel = (RolapCubeLevel) m.getLevel();
            TargetShape shape;
            try {
                shape = shapeFor(memLevel);
            } catch (UnsupportedTranslation ex) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: slicer member " + m
                    + " — " + ex.getMessage());
            }
            RolapStar.Table leafStar = findStarTable(factTable, shape.table);
            if (leafStar == null) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: slicer member " + m
                    + " dim " + shape.tableAlias
                    + " not reachable from fact "
                    + factTable.getAlias());
            }
            if (leafStar != factTable) {
                ensureJoinedChain(b, factTable, leafStar, joinedAliases);
            }
            List<RolapSchema.PhysColumn> keyList =
                shape.attribute.getKeyList();
            for (RolapSchema.PhysColumn kc : keyList) {
                if (!(kc instanceof RolapSchema.PhysRealColumn)) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: slicer member " + m
                        + " key column is non-real ("
                        + kc.getClass().getName() + ")");
                }
            }
            if (keyList.size() == 1) {
                RolapSchema.PhysColumn kc = keyList.get(0);
                PlannerRequest.Column col = new PlannerRequest.Column(
                    kc.relation == null
                        ? shape.tableAlias
                        : kc.relation.getAlias(),
                    ((RolapSchema.PhysRealColumn) kc).name);
                b.addFilter(
                    new PlannerRequest.Filter(col, memberKeyLiteral(m)));
            } else {
                // Composite key: filter every column. Member's
                // getKeyAsList() yields a list of values aligned to
                // keyList for composite-keyed members; single-value
                // keys fall back to the leaf-most column (consistent
                // with MemberListCrossJoinArg leaf-only handling).
                List<Comparable> keyParts = m.getKeyAsList();
                if (keyParts.size() == keyList.size()) {
                    for (int ki = 0; ki < keyList.size(); ki++) {
                        RolapSchema.PhysColumn kc = keyList.get(ki);
                        PlannerRequest.Column col =
                            new PlannerRequest.Column(
                                kc.relation == null
                                    ? shape.tableAlias
                                    : kc.relation.getAlias(),
                                ((RolapSchema.PhysRealColumn) kc).name);
                        b.addFilter(
                            new PlannerRequest.Filter(
                                col, unwrapSqlNull(keyParts.get(ki))));
                    }
                } else if (keyParts.size() == 1) {
                    RolapSchema.PhysColumn leaf =
                        keyList.get(keyList.size() - 1);
                    PlannerRequest.Column col = new PlannerRequest.Column(
                        leaf.relation == null
                            ? shape.tableAlias
                            : leaf.relation.getAlias(),
                        ((RolapSchema.PhysRealColumn) leaf).name);
                    b.addFilter(
                        new PlannerRequest.Filter(
                            col, unwrapSqlNull(m.getKey())));
                } else {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: slicer member " + m
                        + " key arity " + keyParts.size()
                        + " is neither 1 nor keyList arity "
                        + keyList.size());
                }
            }
        }
    }

    /**
     * Restricts the read to the facts of the members that the role can see,
     * where a member in the context has a limited total (rollup policy
     * 'partial' or 'hidden'). Does what legacy
     * {@code SqlConstraintUtils.addRoleAccessConstraints} does.
     */
    private static void addRoleFilters(
        PlannerRequest.Builder b,
        RolapEvaluator evaluator,
        RolapStar.Table factTable,
        Set<String> joinedAliases)
    {
        for (java.util.Map.Entry<mondrian.olap.Level, List<RolapMember>> entry
            : SqlConstraintUtils.getRoleConstraintMembers(
                evaluator.getSchemaReader(), evaluator.getMembers())
                .entrySet())
        {
            List<RolapMember> visible = entry.getValue();
            if (visible.isEmpty()) {
                b.universalFalse(true);
                continue;
            }
            TargetShape shape = shapeFor((RolapCubeLevel) entry.getKey());
            for (RolapMember m : visible) {
                if (m.getKeyAsList().size()
                    != shape.attribute.getKeyList().size())
                {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: role member " + m
                        + " does not have the whole key");
                }
            }
            for (RolapSchema.PhysRelation rel : collectNecjRelations(shape)) {
                RolapStar.Table relStar = findStarTable(factTable, rel);
                if (relStar == null) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: role level " + entry.getKey()
                        + " is not reachable from fact "
                        + factTable.getAlias());
                }
                if (relStar != factTable) {
                    ensureJoinedChain(b, factTable, relStar, joinedAliases);
                }
            }
            addMemberListFilter(b, shape, visible, false);
        }
    }

    /** Pre-computed per-target binding: resolved table + attribute refs
     *  plus any snowflake chain from the dimension-key table to the leaf
     *  (Task L). Shared by the single-target and multi-target paths. */
    private static final class TargetShape {
        final RolapCubeLevel level;
        final RolapAttribute attribute;
        final RolapSchema.PhysRelation table;
        final String tableName;
        final String tableAlias;
        /**
         * Chain of {@link PlannerRequest.Join} edges that must be stitched
         * into the request <em>before</em> this target's projections, so
         * orphan catalog rows on the leaf (rows with no corresponding
         * dim-key row) are filtered out. Emitted in leaf→ancestor order
         * (first edge joins the leaf's immediate parent, etc). The first
         * edge uses {@code leftTable=null} so the renderer resolves the
         * factKey against the leaf scan (LHS of the built rel); subsequent
         * edges use {@code leftTable=} the previous dim alias. Empty for
         * flat (non-snowflake) levels.
         */
        final List<PlannerRequest.Join> dimChain;
        TargetShape(
            RolapCubeLevel level,
            RolapAttribute attribute,
            RolapSchema.PhysRelation table,
            List<PlannerRequest.Join> dimChain)
        {
            this.level = level;
            this.attribute = attribute;
            this.table = table;
            this.tableName = scanName(table);
            this.tableAlias = table.getAlias();
            this.dimChain = dimChain;
        }
    }

    private static TargetShape shapeFor(RolapCubeLevel level) {
        if (level == null) {
            throw new UnsupportedTranslation(
                "fromTupleRead: null level in targets");
        }
        if (level.isAll()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: all-level read not yet supported");
        }
        // Parent-child levels (parentAttribute != null) are allowed:
        // emitTargetProjections additionally projects the parent
        // attribute's key columns so Mondrian's in-memory layer can
        // assemble the recursive hierarchy from a flat (key, parent_key,
        // name) SELECT — equivalent to the legacy SqlMemberSource shape.
        // We do NOT use the closure table here; that path is only
        // needed for native descendants/ancestors enumeration.
        RolapAttribute attribute = level.getAttribute();
        List<RolapSchema.PhysColumn> keyList = attribute.getKeyList();
        if (keyList == null || keyList.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromTupleRead: level has no key columns");
        }
        // Validate every key column is a real column, then pick the
        // leaf-most key as the scan target. Mondrian orders composite
        // keys parent → leaf so the last entry is the most-specific
        // (e.g. [Brand Name] = [product_class.product_family,
        // product_class.product_department, product_class.product_category,
        // product_class.product_subcategory, product.brand_name] — leaf
        // = product). The dim chain then walks back from the leaf through
        // every ancestor relation referenced by the key list, and each
        // key projection uses its own relation alias.
        for (RolapSchema.PhysColumn kc : keyList) {
            if (!(kc instanceof RolapSchema.PhysRealColumn)) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: non-real key expression "
                    + kc.getClass().getName());
            }
        }
        RolapSchema.PhysColumn leafKey = keyList.get(keyList.size() - 1);
        RolapSchema.PhysRelation relation = leafKey.relation;
        if (!isScannable(relation)) {
            throw new UnsupportedTranslation(
                "fromTupleRead: snowflake hierarchy / non-scannable relation "
                + "not yet supported ("
                + (relation == null ? "null" : relation.getClass().getName())
                + ")");
        }
        RolapSchema.PhysRelation table = relation;
        // Task L: if the level's key columns live on a snowflaked dim table
        // reached through intermediate dim tables (e.g. [Product Department]
        // keyed on product_class, reached via product → product_class), emit
        // the full chain as join edges so orphan catalog rows on the leaf
        // table don't leak into the member list. Legacy tuple-read
        // (SqlQueryBuilder.flush + joinToDimensionKey) joins the dim-key
        // table back to the leaf for exactly this reason; see
        // golden-legacy/slicer-where.json for the canonical shape
        // (FROM "product","product_class" WHERE "product"."product_class_id"
        // = "product_class"."product_class_id").
        List<PlannerRequest.Join> dimChain =
            computeTupleReadDimChain(level, table, leafKey);
        // Verify every key column's relation is reachable via the chain
        // (i.e. either the leaf itself or an ancestor join). Mismatches
        // would yield an UNRESOLVED reference at plan time.
        java.util.Set<String> joinedAliases = new java.util.LinkedHashSet<>();
        joinedAliases.add(table.getAlias());
        for (PlannerRequest.Join j : dimChain) {
            joinedAliases.add(j.dimTable);
        }
        // Mondrian's "downward" chain (dimKeyTable → leaf via getKeyPath)
        // covers snowflakes where the dim's keyTable is the snowflake
        // root and the level keys live downstream. For the inverse case
        // — the dim's keyTable IS the leaf (Products dim: keyTable=
        // product, ancestor key columns on product_class) — getKeyPath
        // walks upward and the existing chain ends at the wrong relation.
        // Fill in the missing ancestor joins by walking the schema's
        // link set: for every key column whose relation is not yet
        // joined, find the FK link connecting it to a relation that
        // IS joined and emit a Join edge. Walk BOTH the current level's
        // keyList AND every parent level's keyList — the projection
        // step emits ancestor-key columns for every non-all ancestor.
        java.util.List<RolapSchema.PhysColumn> allKeyCols =
            new java.util.ArrayList<>(keyList);
        java.util.List<? extends RolapCubeLevel> hierLevels =
            level.getHierarchy().getLevelList();
        for (int li = 0; li < level.getDepth(); li++) {
            RolapCubeLevel anc = hierLevels.get(li);
            if (anc.isAll() || anc.getAttribute() == null) {
                continue;
            }
            java.util.List<RolapSchema.PhysColumn> ancKeys =
                anc.getAttribute().getKeyList();
            if (ancKeys != null) {
                allKeyCols.addAll(ancKeys);
            }
        }
        for (RolapSchema.PhysColumn kc : allKeyCols) {
            String a = kc.relation == null ? null : kc.relation.getAlias();
            if (a == null || joinedAliases.contains(a)) {
                continue;
            }
            if (!isScannable(kc.relation)) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: ancestor key relation is not "
                    + "scannable (got "
                    + kc.relation.getClass().getName() + ")");
            }
            RolapSchema.PhysRelation ancestor = kc.relation;
            PlannerRequest.Join up = buildUpwardJoin(
                table, ancestor, joinedAliases, level, keyList);
            dimChain = new java.util.ArrayList<>(dimChain);
            dimChain.add(up);
            joinedAliases.add(ancestor.getAlias());
        }
        return new TargetShape(level, attribute, table, dimChain);
    }

    /**
     * Find the FK link connecting {@code ancestor} to any
     * already-joined relation (typically {@code leaf}) and return a
     * {@link PlannerRequest.Join} that joins {@code ancestor} into the
     * tree. Throws {@link UnsupportedTranslation} if no single-hop link
     * exists or its arity is unsupported.
     */
    private static PlannerRequest.Join buildUpwardJoin(
        RolapSchema.PhysRelation leaf,
        RolapSchema.PhysRelation ancestor,
        java.util.Set<String> joinedAliases,
        RolapCubeLevel level,
        java.util.List<RolapSchema.PhysColumn> keyList)
    {
        RolapSchema.PhysSchema physSchema = leaf.getSchema();
        for (RolapSchema.PhysLink link : physSchema.getLinks()) {
            RolapSchema.PhysRelation target = link.targetRelation;
            RolapSchema.PhysKey src = link.getSourceKey();
            RolapSchema.PhysRelation source = src == null
                ? null
                : src.getRelation();
            if (source == null) {
                continue;
            }
            boolean targetIsAncestor =
                isScannable(target)
                && target.getAlias().equals(ancestor.getAlias());
            boolean sourceIsAncestor =
                isScannable(source)
                && source.getAlias().equals(ancestor.getAlias());
            if (!targetIsAncestor && !sourceIsAncestor) {
                continue;
            }
            RolapSchema.PhysRelation other =
                targetIsAncestor ? source : target;
            if (!isScannable(other)) {
                continue;
            }
            String otherAlias = other.getAlias();
            if (!joinedAliases.contains(otherAlias)) {
                continue;
            }
            java.util.List<RolapSchema.PhysColumn> fkCols =
                link.getColumnList();
            java.util.List<RolapSchema.PhysColumn> pkCols =
                src.getColumnList();
            if (fkCols.size() != 1 || pkCols.size() != 1) {
                continue;
            }
            RolapSchema.PhysColumn fkCol = fkCols.get(0);
            RolapSchema.PhysColumn pkCol = pkCols.get(0);
            if (!(fkCol instanceof RolapSchema.PhysRealColumn)
                || !(pkCol instanceof RolapSchema.PhysRealColumn))
            {
                continue;
            }
            String fkName = ((RolapSchema.PhysRealColumn) fkCol).name;
            String pkName = ((RolapSchema.PhysRealColumn) pkCol).name;
            // Always join: dimTable=ancestor, factKey=column on the
            // already-joined side, dimKey=column on ancestor. The
            // FK lives on link.targetRelation, PK on src.relation.
            String ancestorKey;
            String otherKey;
            if (targetIsAncestor) {
                ancestorKey = fkName;
                otherKey = pkName;
            } else {
                ancestorKey = pkName;
                otherKey = fkName;
            }
            return PlannerRequest.Join.chained(
                otherAlias, otherKey, scanName(ancestor), ancestorKey);
        }
        StringBuilder keys = new StringBuilder();
        for (RolapSchema.PhysColumn k : keyList) {
            if (keys.length() > 0) {
                keys.append(", ");
            }
            keys.append(
                k.relation == null ? "null" : k.relation.getAlias())
                .append('.').append(k.name);
        }
        throw new UnsupportedTranslation(
            "fromTupleRead: no FK link from ancestor "
            + ancestor.getAlias() + " to any joined relation "
            + joinedAliases + " (level=" + level.getUniqueName()
            + " keys=[" + keys + "])");
    }

    /**
     * Returns the chain of joins from the level's dimension-key table down
     * to the leaf {@code keyTable}, excluding the leaf itself (which is
     * already the target's scan). Empty when the dimension is flat (key
     * columns live on the dim-key table). Returned edges are ordered so
     * that callers can emit them in request order (leaf-to-ancestor):
     * the first edge joins the leaf's immediate parent, the second the
     * grandparent, etc. Each edge's {@code leftTable} is null for the
     * first edge (LHS is the leaf scan) and set to the previous edge's
     * dim alias for subsequent edges so the renderer can disambiguate
     * column names shared across the chain.
     */
    private static List<PlannerRequest.Join> computeTupleReadDimChain(
        RolapCubeLevel level, RolapSchema.PhysRelation keyTable)
    {
        return computeTupleReadDimChain(
            level, keyTable, level.getAttribute().getKeyList().get(0));
    }

    private static List<PlannerRequest.Join> computeTupleReadDimChain(
        RolapCubeLevel level,
        RolapSchema.PhysRelation keyTable,
        RolapSchema.PhysColumn seedKey)
    {
        RolapCubeDimension dim = level.getDimension();
        if (dim == null) {
            return java.util.Collections.emptyList();
        }
        RolapSchema.PhysRelation dimKeyTable;
        try {
            dimKeyTable = dim.getKeyTable();
        } catch (RuntimeException ex) {
            // Some synthetic dimensions (e.g. Measures) throw here; a
            // level on such a dim never reaches a snowflake shape.
            return java.util.Collections.emptyList();
        }
        if (dimKeyTable == null || dimKeyTable == keyTable) {
            return java.util.Collections.emptyList();
        }
        RolapSchema.PhysPath path;
        try {
            path = dim.getKeyPath(seedKey);
        } catch (RuntimeException ex) {
            throw new UnsupportedTranslation(
                "fromTupleRead: cannot resolve join path from dimension "
                + "key " + dimKeyTable.getAlias() + " to key column "
                + seedKey + ": " + ex.getMessage());
        }
        // path.hopList: Hop(dimKeyTable, null), Hop(next, link1), …,
        //   Hop(leaf, linkN). We want every hop EXCEPT the leaf, emitted
        //   in reverse (leaf-adjacent first) so PlannerRequest Join
        //   sequencing works out.
        List<RolapSchema.PhysHop> hops = path.hopList;
        if (hops.isEmpty() || hops.get(hops.size() - 1).relation != keyTable) {
            throw new UnsupportedTranslation(
                "fromTupleRead: dim-key path does not end at leaf table "
                + keyTable.getAlias()
                + " (got " + (hops.isEmpty()
                    ? "<empty>"
                    : hops.get(hops.size() - 1).relation.getAlias())
                + ")");
        }
        List<PlannerRequest.Join> out = new java.util.ArrayList<>();
        String prevAlias = null; // null => LHS is the leaf scan
        // Walk from the leaf's immediate parent upwards.
        for (int i = hops.size() - 2; i >= 0; i--) {
            RolapSchema.PhysHop hop = hops.get(i);
            RolapSchema.PhysRelation ancestor = hop.relation;
            if (!isScannable(ancestor)) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: non-scannable dim in chain: "
                    + (ancestor == null
                        ? "null"
                        : ancestor.getClass().getName()));
            }
            // The link connecting this ancestor to the next-child-toward-
            // leaf lives on hops.get(i+1).link. For the canonical
            // fact→product→product_class snowflake the link targetRelation
            // is `product` (FK side) and sourceKey.relation is
            // `product_class` (PK side); but either orientation must
            // work mid-chain.
            RolapSchema.PhysHop nextChildHop = hops.get(i + 1);
            RolapSchema.PhysLink link = nextChildHop.link;
            if (link == null) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: null link on dim hop "
                    + nextChildHop.relation.getAlias());
            }
            RolapSchema.PhysRelation childRel = nextChildHop.relation;
            List<RolapSchema.PhysColumn> fkCols = link.getColumnList();
            if (fkCols.size() != 1) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: composite FK keys not supported in "
                    + "snowflake chain (arity=" + fkCols.size() + ")");
            }
            RolapSchema.PhysColumn fkCol = fkCols.get(0);
            RolapSchema.PhysKey srcKey = link.getSourceKey();
            List<RolapSchema.PhysColumn> pkCols = srcKey.getColumnList();
            if (pkCols.size() != 1) {
                throw new UnsupportedTranslation(
                    "fromTupleRead: composite PK keys not supported in "
                    + "snowflake chain (arity=" + pkCols.size() + ")");
            }
            RolapSchema.PhysColumn pkCol = pkCols.get(0);
            if (!(fkCol instanceof RolapSchema.PhysRealColumn)
                || !(pkCol instanceof RolapSchema.PhysRealColumn))
            {
                throw new UnsupportedTranslation(
                    "fromTupleRead: non-real FK/PK column in snowflake "
                    + "chain edge " + ancestor.getAlias() + "→"
                    + childRel.getAlias());
            }
            String fkName = ((RolapSchema.PhysRealColumn) fkCol).name;
            String pkName = ((RolapSchema.PhysRealColumn) pkCol).name;
            // Figure out which side of the link is the "child" (LHS, i.e.
            // closer to the leaf in our reverse walk) vs the "ancestor".
            // The renderer expects leftKey on the LHS table and dimKey on
            // the RHS. RHS = ancestor here (we're joining ancestor onto
            // an already-built chain rooted at leaf).
            String leftKey;
            String rightKey;
            if (link.targetRelation == childRel
                && srcKey.getRelation() == ancestor)
            {
                // Child holds FK (e.g. product.product_class_id → product_class.product_class_id).
                leftKey = fkName;
                rightKey = pkName;
            } else if (link.targetRelation == ancestor
                && srcKey.getRelation() == childRel)
            {
                // Ancestor holds FK, child holds PK — reverse link.
                leftKey = pkName;
                rightKey = fkName;
            } else {
                throw new UnsupportedTranslation(
                    "fromTupleRead: PhysLink endpoints do not match "
                    + "ancestor/child pair ("
                    + ancestor.getAlias() + " / " + childRel.getAlias()
                    + ")");
            }
            String ancestorAlias = ancestor.getAlias();
            // Issue #46 third-class fix: pass physical name so
            // CalciteSqlPlanner.build can scan(physName).as(alias) for
            // schemas with multiple DimensionUsages of the same shared
            // dim (Mondrian aliases each as store_1, store_2, ...).
            String ancestorPhysName =
                ancestor instanceof RolapSchema.PhysTable
                    ? ((RolapSchema.PhysTable) ancestor).getName()
                    : null;
            PlannerRequest.Join edge = new PlannerRequest.Join(
                ancestorAlias, leftKey, rightKey,
                PlannerRequest.JoinKind.INNER, prevAlias,
                (ancestorPhysName == null
                    || ancestorPhysName.equals(ancestorAlias))
                    ? null : ancestorPhysName);
            out.add(edge);
            prevAlias = ancestorAlias;
        }
        return out;
    }

    /**
     * Emits a single target's projections + order-by into the shared
     * builder. Projection order mirrors legacy {@code addLevelMemberSql}'s
     * net effect for the leaf level: key columns (full list, parent-most
     * to leaf-most), then order-by columns, then nameExp, then captionExp.
     * Duplicate columns (same alias+name) are skipped.
     *
     * <p>Legacy builds this order indirectly — its outer loop walks from
     * the root level down to {@code levelDepth} and for each ancestor
     * level issues the orderBy/key/name/caption batch in source order.
     * The ancestor's orderBy is the parent-most key column, which is why
     * parent keys end up first in the SELECT list. Because the leaf's
     * attribute keyList already enumerates every ancestor key in
     * parent-to-leaf order (e.g. {@code [product_family,
     * product_department]} for {@code [Product].[Product Department]}),
     * emitting keyList first — before the leaf's own orderBy, which for
     * a composite-key level is just the leaf name column — reproduces
     * the same column ordinals legacy's layout builder recorded. See
     * Task J for the drift this fixes: parent/leaf positions were
     * swapped on the axis because orderBy was emitted first and
     * consumed the leaf column before the key loop got to it.
     *
     * <p>Every key column is added to the ORDER BY, in parent-most-first
     * order — matching legacy's behaviour, which flags each key column
     * with {@code SELECT_ORDER} / {@code SELECT_GROUP_ORDER} on the
     * last target. An explicit {@code getOrderByList()} (non-key) adds
     * additional ORDER BY entries after the key ones.
     */
    private static void emitTargetProjections(
        PlannerRequest.Builder b,
        Set<String> seen,
        TargetShape t)
    {
        // Mirror legacy SqlTupleReader.addLevelMemberSql exactly: walk every
        // non-all level root → leaf, and per level emit (in this order)
        // parent-attribute keys, orderBy columns, key columns, name, caption
        // and explicit-property key columns. The tuple reader reads result
        // columns positionally against the LevelColumnLayout built by that
        // same method, so the projection's column SET and ORDER must match
        // it column-for-column. Two consequences this fixes:
        //   #91 — a snowflake leaf with a distinct name column (e.g.
        //         [Product Name]: orderBy defaults to product_name, so the
        //         name column must precede the product_id key); emitting
        //         key-before-name mis-keyed the members.
        //   #92 — a deep leaf carrying member-property columns (e.g.
        //         [Store Name]'s store_type/manager/sqft/...); omitting them
        //         left the SELECT short of the layout's column count and
        //         tripped "types cardinality != column count".
        // Only orderBy + key columns contribute to ORDER BY (Clause
        // SELECT_ORDER in legacy); name/caption/properties are SELECT-only.
        // This is the dim-rooted (DISTINCT, no GROUP BY) analogue of
        // emitNecjTargetProjections.
        java.util.List<? extends RolapCubeLevel> hierarchyLevels =
            t.level.getHierarchy().getLevelList();
        int leafDepth = t.level.getDepth();
        for (int i = 0; i <= leafDepth; i++) {
            RolapCubeLevel currLevel = hierarchyLevels.get(i);
            if (currLevel.isAll()) {
                continue;
            }
            RolapAttribute attr = currLevel.getAttribute();

            // Parent-attribute keys (parent-child levels only). Mondrian's
            // SqlMemberSource needs these to build the recursive hierarchy;
            // legacy emits them ahead of the level's own columns.
            RolapAttribute parentAttr = currLevel.getParentAttribute();
            if (parentAttr != null) {
                for (RolapSchema.PhysColumn pkc : parentAttr.getKeyList()) {
                    emitTargetColumn(b, seen, pkc, "parent-key", false);
                }
            }

            for (RolapSchema.PhysColumn o : attr.getOrderByList()) {
                emitTargetColumn(b, seen, o, "order-by", true);
            }
            for (RolapSchema.PhysColumn kc : attr.getKeyList()) {
                emitTargetColumn(b, seen, kc, "key", true);
            }
            RolapSchema.PhysColumn nameExp = attr.getNameExp();
            if (nameExp != null) {
                emitTargetColumn(b, seen, nameExp, "name", false);
            }
            RolapSchema.PhysColumn captionExp = attr.getCaptionExp();
            if (captionExp != null) {
                emitTargetColumn(b, seen, captionExp, "caption", false);
            }
            // Explicit member properties: legacy projects each property's
            // (single) key column. Without them the JDBC result has fewer
            // columns than the layout expects (#92).
            for (RolapProperty property : attr.getExplicitProperties()) {
                if (property.getAttribute().getKeyList().size() != 1) {
                    throw new UnsupportedTranslation(
                        "fromTupleRead: property " + property
                        + " has composite key");
                }
                emitTargetColumn(
                    b, seen,
                    property.getAttribute().getKeyList().get(0),
                    "property", false);
            }
        }
    }

    /**
     * Emit one plain-enumeration projection (deduped by {@code (alias,
     * name)} via {@code seen}) and, for orderBy/key roles, an ASC ORDER BY
     * on the same column. The column references its own relation alias so
     * snowflake ancestor columns resolve against the right table.
     */
    private static void emitTargetColumn(
        PlannerRequest.Builder b,
        Set<String> seen,
        RolapSchema.PhysColumn col,
        String role,
        boolean orderBy)
    {
        String alias = col.relation == null ? null : col.relation.getAlias();
        PlannerRequest.Column proj = asProjection(col, alias, role);
        // asProjection may unwrap a calc column to a different relation; use
        // its resolved alias for both the dedup tag and the ORDER BY.
        String tag = proj.table + "." + proj.name;
        if (seen.add(tag)) {
            b.addProjection(proj);
            if (orderBy) {
                b.addOrderBy(
                    new PlannerRequest.OrderBy(
                        proj, PlannerRequest.Order.ASC));
            }
        }
    }

    private static PlannerRequest.Column asProjection(
        RolapSchema.PhysColumn col, String tableAlias, String role)
    {
        // Unwrap a PhysCalcColumn whose entire expression is a single
        // PhysRealColumn reference. FoodMart's [Customer].fullname for
        // the generic dialect is defined as <CalculatedColumnDef>
        // <ExpressionView><SQL dialect='generic'><Column name='fullname'/>
        // — a calc-column wrapping one real column. Treat it as that
        // column; arbitrary calc expressions (CONCAT, +, ||, CASE) still
        // throw with the SQL shape attached so we can grow coverage.
        RolapSchema.PhysColumn effective = unwrapToRealColumn(col);
        if (!(effective instanceof RolapSchema.PhysRealColumn)) {
            // #108: a native tier / duration computed column renders as a
            // structured CASE / date-diff on the projection (group-by)
            // path. Try that before bailing — but only after the
            // unwrap-first attempt above, so single-real-column calc
            // wrappers (e.g. FoodMart fullname) still collapse to a plain
            // column and do not regress.
            if (col instanceof RolapSchema.PhysComputedColumn) {
                PlannerRequest.ComputedExpr ce =
                    computedExprOf(
                        (RolapSchema.PhysComputedColumn) col, tableAlias);
                return new PlannerRequest.Column(tableAlias, col.name, ce);
            }
            String shape = "";
            if (col instanceof RolapSchema.PhysCalcColumn) {
                try {
                    shape = " [sql=" + col.toSql() + "]";
                } catch (RuntimeException ignored) {
                    // best-effort; toSql may NPE pre-compute.
                }
            }
            throw new UnsupportedTranslation(
                "fromTupleRead: non-real " + role + " expression "
                + col.getClass().getName() + shape);
        }
        if (effective.relation == null
            || !tableAlias.equals(effective.relation.getAlias()))
        {
            throw new UnsupportedTranslation(
                "fromTupleRead: " + role + " column on different relation "
                + "(expected alias=" + tableAlias + ", got "
                + (effective.relation == null
                    ? "null"
                    : effective.relation.getAlias())
                + ")");
        }
        return new PlannerRequest.Column(tableAlias, effective.name);
    }

    /**
     * If {@code col} is a {@link RolapSchema.PhysCalcColumn} whose entire
     * expression is a single {@link RolapSchema.PhysRealColumn} reference,
     * return that real column. Otherwise return {@code col} unchanged.
     *
     * <p>Use this before bailing on a "non-real" expression — it lets
     * single-column calc-column wrappers (defined for
     * cross-dialect schema portability) translate to plain column
     * projections instead of forcing a legacy SQL fallback.
     */
    /** Sentinel returned by {@link #literalCalcValue} when the calc column
     *  cannot be reduced to a single literal value. */
    private static final Object UNRESOLVED_LITERAL = new Object();

    /** Sentinel used in {@link PlannerRequest.TupleFilter} row values
     *  to mean "no constraint on this column for this row" — emitted
     *  by the segment-load OrPredicate translator when an AND child
     *  covers only a subset of the OR's columns. The renderer skips
     *  columns whose value is this sentinel when building the row's
     *  AND predicate. */
    public static final Object WILDCARD_VALUE = new Object();

    /**
     * #105: attach the active connection's resolved query-parameter context
     * to a PlannerRequest builder, so parameter-bound filters built into the
     * request resolve their validated, typed values at the single render
     * seam. Reads the context off the current {@link mondrian.server.Locus}
     * (execution → statement → connection); a no-op (EMPTY) when there is no
     * active Locus (e.g. a unit test driving the planner directly, which
     * sets the context on the builder itself).
     */
    static void attachParamContext(PlannerRequest.Builder b) {
        mondrian.server.Locus locus = mondrian.server.Locus.peekOrNull();
        if (locus == null
            || locus.execution == null
            || locus.execution.getMondrianStatement() == null)
        {
            return;
        }
        mondrian.rolap.RolapConnection conn =
            locus.execution.getMondrianStatement().getMondrianConnection();
        if (conn == null) {
            return;
        }
        mondrian.calcite.QueryParameterContext ctx =
            conn.getQueryParameterContext();
        if (ctx != null && !ctx.isEmpty()) {
            b.paramContext(ctx);
        }
    }

    /**
     * If {@code col} is a {@link RolapSchema.PhysCalcColumn} whose SQL
     * is a pure literal (integer / decimal / NULL / single-quoted
     * string, possibly with surrounding whitespace), return the
     * parsed Java value. Otherwise return {@link #UNRESOLVED_LITERAL}.
     *
     * <p>Used by the segment-load measure path to translate
     * {@code <CalculatedColumnDef><SQL>0</SQL>} and friends into a
     * Calcite {@code SUM(literal)} call instead of falling back.
     */
    private static Object literalCalcValue(RolapSchema.PhysColumn col) {
        if (!(col instanceof RolapSchema.PhysCalcColumn)) {
            return UNRESOLVED_LITERAL;
        }
        String sql;
        try {
            sql = col.toSql();
        } catch (RuntimeException e) {
            return UNRESOLVED_LITERAL;
        }
        if (sql == null) {
            return null;
        }
        String s = sql.trim();
        if (s.isEmpty() || s.equalsIgnoreCase("NULL")) {
            return null;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException ignored) {
            // fall through
        }
        try {
            return new java.math.BigDecimal(s);
        } catch (NumberFormatException ignored) {
            // fall through
        }
        // Single-quoted string literal: 'foo' or 'it''s'.
        if (s.length() >= 2 && s.charAt(0) == '\''
            && s.charAt(s.length() - 1) == '\'')
        {
            return s.substring(1, s.length() - 1).replace("''", "'");
        }
        return UNRESOLVED_LITERAL;
    }

    /** Regex for the connective text between operands in the canonical
     *  Promotion-Sales-shaped CASE. Captures the comparison literal in
     *  group 1 and the THEN literal in group 2. Matches with leading
     *  and trailing whitespace tolerance. */
    private static final java.util.regex.Pattern CASE_MID_RE =
        java.util.regex.Pattern.compile(
            "\\s*=\\s*([-+]?[0-9]+(?:\\.[0-9]+)?)\\s+then\\s+"
            + "([-+]?[0-9]+(?:\\.[0-9]+)?|NULL|null)\\s+else\\s*",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * If {@code col} is a {@link RolapSchema.PhysCalcColumn} whose
     * PhysExpr list matches the canonical Promotion-Sales-shaped CASE
     * (canon: {@code case when <col> = <lit> then <lit> else <col> end}),
     * return a {@link PlannerRequest.CaseExpr} descriptor. Otherwise
     * return {@code null}.
     *
     * <p>Whitespace-only PhysTextExpr nodes (from XML pretty-printing)
     * are skipped during list traversal.
     */
    private static PlannerRequest.CaseExpr caseExprFromCalc(
        RolapSchema.PhysColumn col, String factAlias)
    {
        if (!(col instanceof RolapSchema.PhysCalcColumn)) {
            return null;
        }
        List<RolapSchema.PhysExpr> list =
            ((RolapSchema.PhysCalcColumn) col).getList();
        if (list == null || list.isEmpty()) {
            return null;
        }
        // Strip whitespace-only PhysTextExpr nodes.
        List<RolapSchema.PhysExpr> trimmed = new java.util.ArrayList<>();
        for (RolapSchema.PhysExpr e : list) {
            if (e instanceof RolapSchema.PhysTextExpr
                && (e.toSql() == null || e.toSql().trim().isEmpty()))
            {
                continue;
            }
            trimmed.add(e);
        }
        // Expect 5 elements: TEXT("case when "), COL, TEXT(" = N then N else "),
        // COL, TEXT(" end").
        if (trimmed.size() != 5) {
            return null;
        }
        if (!(trimmed.get(0) instanceof RolapSchema.PhysTextExpr)
            || !(trimmed.get(1) instanceof RolapSchema.PhysRealColumn)
            || !(trimmed.get(2) instanceof RolapSchema.PhysTextExpr)
            || !(trimmed.get(3) instanceof RolapSchema.PhysRealColumn)
            || !(trimmed.get(4) instanceof RolapSchema.PhysTextExpr))
        {
            return null;
        }
        String head = trimmed.get(0).toSql().trim().toLowerCase(
            java.util.Locale.ROOT);
        String tail = trimmed.get(4).toSql().trim().toLowerCase(
            java.util.Locale.ROOT);
        if (!head.equals("case when") || !tail.equals("end")) {
            return null;
        }
        java.util.regex.Matcher mid = CASE_MID_RE.matcher(
            trimmed.get(2).toSql());
        if (!mid.matches()) {
            return null;
        }
        Object whenLit = parseNumericOrNull(mid.group(1));
        Object thenLit = parseNumericOrNull(mid.group(2));
        if (whenLit == UNRESOLVED_LITERAL || thenLit == UNRESOLVED_LITERAL) {
            return null;
        }
        RolapSchema.PhysRealColumn whenCol =
            (RolapSchema.PhysRealColumn) trimmed.get(1);
        RolapSchema.PhysRealColumn elseCol =
            (RolapSchema.PhysRealColumn) trimmed.get(3);
        return new PlannerRequest.CaseExpr(
            new PlannerRequest.Column(
                whenCol.relation == null
                    ? factAlias
                    : whenCol.relation.getAlias(),
                whenCol.name),
            whenLit,
            thenLit == null
                ? PlannerRequest.Measure.NULL_LITERAL
                : thenLit,
            new PlannerRequest.Column(
                elseCol.relation == null
                    ? factAlias
                    : elseCol.relation.getAlias(),
                elseCol.name));
    }

    /** If the calculated member's formula is a simple binary
     *  arithmetic of two stored-measure references on real columns
     *  (e.g. [Profit] = [Store Sales] - [Store Cost]), return an
     *  {@link PlannerRequest.ArithExpr} that aggregates the
     *  difference. Otherwise return null.
     *
     *  <p>Optional parens are unwrapped. The two stored measures
     *  must live on the same fact table; otherwise this returns
     *  null and the caller falls through to the strict-mode error. */
    private static PlannerRequest.ArithExpr calcMeasureArithExpr(
        mondrian.rolap.RolapCalculatedMember calc)
    {
        mondrian.olap.Formula formula = calc.getFormula();
        if (formula == null) {
            return null;
        }
        mondrian.olap.Exp formulaExpr = formula.getExpression();
        // Unwrap '()' wrappers.
        while (formulaExpr instanceof mondrian.mdx.ResolvedFunCall
            && "()".equals(
                ((mondrian.mdx.ResolvedFunCall) formulaExpr)
                    .getFunDef().getName())
            && ((mondrian.mdx.ResolvedFunCall) formulaExpr).getArgs().length
                == 1)
        {
            formulaExpr =
                ((mondrian.mdx.ResolvedFunCall) formulaExpr).getArgs()[0];
        }
        if (!(formulaExpr instanceof mondrian.mdx.ResolvedFunCall)) {
            return null;
        }
        mondrian.mdx.ResolvedFunCall call =
            (mondrian.mdx.ResolvedFunCall) formulaExpr;
        PlannerRequest.ArithOp op =
            arithOpFromText(call.getFunDef().getName());
        if (op == null || call.getArgs().length != 2) {
            return null;
        }
        RolapSchema.PhysRealColumn lhsCol = stowedMeasureColumn(
            call.getArgs()[0]);
        RolapSchema.PhysRealColumn rhsCol = stowedMeasureColumn(
            call.getArgs()[1]);
        if (lhsCol == null || rhsCol == null) {
            return null;
        }
        return new PlannerRequest.ArithExpr(
            new PlannerRequest.Column(
                lhsCol.relation.getAlias(), lhsCol.name),
            op,
            new PlannerRequest.Column(
                rhsCol.relation.getAlias(), rhsCol.name));
    }

    /** Helper for {@link #calcMeasureArithExpr}: unwrap an
     *  {@code MemberExpr} resolving to a {@link
     *  mondrian.rolap.RolapStoredMeasure} with a
     *  {@link RolapSchema.PhysRealColumn} expression. */
    private static RolapSchema.PhysRealColumn stowedMeasureColumn(
        mondrian.olap.Exp e)
    {
        if (!(e instanceof mondrian.mdx.MemberExpr)) {
            return null;
        }
        mondrian.olap.Member m = ((mondrian.mdx.MemberExpr) e).getMember();
        if (!(m instanceof mondrian.rolap.RolapStoredMeasure)) {
            return null;
        }
        RolapSchema.PhysColumn col =
            ((mondrian.rolap.RolapStoredMeasure) m).getExpr();
        if (col instanceof RolapSchema.PhysRealColumn
            && col.relation != null)
        {
            return (RolapSchema.PhysRealColumn) col;
        }
        return null;
    }

    /** Map of supported arithmetic operator tokens (trimmed text)
     *  to {@link PlannerRequest.ArithOp}. Multi-char tokens like
     *  {@code ||} are not arithmetic — they're string concatenation
     *  and need their own path. */
    private static PlannerRequest.ArithOp arithOpFromText(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        if ("+".equals(t)) {
            return PlannerRequest.ArithOp.PLUS;
        }
        if ("-".equals(t)) {
            return PlannerRequest.ArithOp.MINUS;
        }
        if ("*".equals(t)) {
            return PlannerRequest.ArithOp.TIMES;
        }
        if ("/".equals(t)) {
            return PlannerRequest.ArithOp.DIVIDE;
        }
        return null;
    }

    /**
     * If {@code col} is a {@link RolapSchema.PhysCalcColumn} whose
     * PhysExpr list matches a binary arithmetic shape
     * ({@code col1 <op> col2}, where {@code <op>} is one of
     * {@code + - * /}), return a {@link PlannerRequest.ArithExpr}.
     * Otherwise return {@code null}.
     */
    private static PlannerRequest.ArithExpr arithExprFromCalc(
        RolapSchema.PhysColumn col, String factAlias)
    {
        if (!(col instanceof RolapSchema.PhysCalcColumn)) {
            return null;
        }
        List<RolapSchema.PhysExpr> list =
            ((RolapSchema.PhysCalcColumn) col).getList();
        if (list == null || list.isEmpty()) {
            return null;
        }
        List<RolapSchema.PhysExpr> trimmed = new java.util.ArrayList<>();
        for (RolapSchema.PhysExpr e : list) {
            if (e instanceof RolapSchema.PhysTextExpr
                && (e.toSql() == null || e.toSql().trim().isEmpty()))
            {
                continue;
            }
            trimmed.add(e);
        }
        // Expect 3 elements: COL, TEXT(op), COL.
        if (trimmed.size() != 3
            || !(trimmed.get(0) instanceof RolapSchema.PhysRealColumn)
            || !(trimmed.get(1) instanceof RolapSchema.PhysTextExpr)
            || !(trimmed.get(2) instanceof RolapSchema.PhysRealColumn))
        {
            return null;
        }
        PlannerRequest.ArithOp op =
            arithOpFromText(trimmed.get(1).toSql());
        if (op == null) {
            return null;
        }
        RolapSchema.PhysRealColumn lhs =
            (RolapSchema.PhysRealColumn) trimmed.get(0);
        RolapSchema.PhysRealColumn rhs =
            (RolapSchema.PhysRealColumn) trimmed.get(2);
        return new PlannerRequest.ArithExpr(
            new PlannerRequest.Column(
                lhs.relation == null
                    ? factAlias
                    : lhs.relation.getAlias(),
                lhs.name),
            op,
            new PlannerRequest.Column(
                rhs.relation == null
                    ? factAlias
                    : rhs.relation.getAlias(),
                rhs.name));
    }

    /** Parse a string as a numeric literal or SQL NULL. Returns
     *  Java null for NULL/null, Long for integers, BigDecimal for
     *  decimals, or {@link #UNRESOLVED_LITERAL} on parse failure. */
    private static Object parseNumericOrNull(String s) {
        if (s == null) {
            return UNRESOLVED_LITERAL;
        }
        String t = s.trim();
        if (t.equalsIgnoreCase("NULL")) {
            return null;
        }
        try {
            return Long.parseLong(t);
        } catch (NumberFormatException ignored) {
            // fall through
        }
        try {
            return new java.math.BigDecimal(t);
        } catch (NumberFormatException ignored) {
            // fall through
        }
        return UNRESOLVED_LITERAL;
    }

    /**
     * #108: translate a {@link RolapSchema.PhysComputedColumn}'s structured
     * spec into a {@link PlannerRequest.ComputedExpr} the renderer can turn
     * into dialect-correct Rex. Embedded source columns are resolved to
     * {@code tableAlias}-qualified {@link PlannerRequest.Column}s.
     *
     * @throws UnsupportedTranslation if an embedded column lives on a
     *     different relation than {@code tableAlias} (the renderer assumes
     *     a single-relation reference, as the projection path does).
     */
    private static PlannerRequest.ComputedExpr computedExprOf(
        RolapSchema.PhysComputedColumn col, String tableAlias)
    {
        RolapSchema.ComputedSpec spec = col.spec;
        if (spec instanceof RolapSchema.TierSpec) {
            RolapSchema.TierSpec t = (RolapSchema.TierSpec) spec;
            PlannerRequest.Column source =
                computedSourceColumn(t.column, tableAlias);
            List<PlannerRequest.TierBranch> branches =
                new java.util.ArrayList<PlannerRequest.TierBranch>(
                    t.bins.size());
            for (RolapSchema.TierBin bin : t.bins) {
                branches.add(
                    new PlannerRequest.TierBranch(bin.boundary, bin.label));
            }
            return new PlannerRequest.TierExpr(source, branches);
        }
        if (spec instanceof RolapSchema.DurationSpec) {
            RolapSchema.DurationSpec d = (RolapSchema.DurationSpec) spec;
            return new PlannerRequest.DurationExpr(
                computedSourceColumn(d.startColumn, tableAlias),
                computedSourceColumn(d.endColumn, tableAlias),
                PlannerRequest.DurationUnit.valueOf(d.unit.name()));
        }
        throw new UnsupportedTranslation(
            "fromTupleRead: unknown computed spec "
            + spec.getClass().getName());
    }

    /** Resolve an embedded computed-column source to a qualified
     *  {@link PlannerRequest.Column}, verifying it lives on the expected
     *  relation. */
    private static PlannerRequest.Column computedSourceColumn(
        RolapSchema.PhysColumn col, String tableAlias)
    {
        if (col.relation == null
            || !tableAlias.equals(col.relation.getAlias()))
        {
            throw new UnsupportedTranslation(
                "fromTupleRead: computed-column source on different relation "
                + "(expected alias=" + tableAlias + ", got "
                + (col.relation == null ? "null" : col.relation.getAlias())
                + ")");
        }
        return new PlannerRequest.Column(tableAlias, col.name);
    }

    private static RolapSchema.PhysColumn unwrapToRealColumn(
        RolapSchema.PhysColumn col)
    {
        if (!(col instanceof RolapSchema.PhysCalcColumn)) {
            return col;
        }
        List<RolapSchema.PhysExpr> list =
            ((RolapSchema.PhysCalcColumn) col).getList();
        if (list == null || list.isEmpty()) {
            return col;
        }
        // The XML loader interleaves whitespace PhysTextExpr nodes around
        // <Column/> children (e.g. <SQL>\n  <Column name='fullname'/>\n
        // </SQL>). Strip those, then look for a sole PhysRealColumn.
        RolapSchema.PhysRealColumn only = null;
        for (RolapSchema.PhysExpr e : list) {
            if (e instanceof RolapSchema.PhysTextExpr) {
                String s = e.toSql();
                if (s == null || s.trim().isEmpty()) {
                    continue;
                }
                return col; // non-whitespace text → real expression
            }
            if (e instanceof RolapSchema.PhysRealColumn) {
                if (only != null) {
                    return col; // multiple column refs
                }
                only = (RolapSchema.PhysRealColumn) e;
                continue;
            }
            return col; // other PhysExpr type (nested calc, etc.)
        }
        return only != null ? only : col;
    }

    /**
     * Attempt to translate an aggregate-segment-load context (the
     * {@code GroupingSetsList} + compound-predicate shape used by
     * {@code SegmentLoader.createExecuteSql}) into a
     * {@link PlannerRequest}. Throws {@link UnsupportedTranslation} when
     * the shape is outside the currently-supported subset; the caller
     * then falls back to the legacy SQL string.
     *
     * <p>Worktree-#1 (Task B) supported shape:
     * <ul>
     *   <li>Single grouping set (no GROUPING SETS rollup).</li>
     *   <li>No compound predicates.</li>
     *   <li>All measures use SUM aggregator, live on the fact table,
     *       and have a {@link RolapSchema.PhysRealColumn} expression.</li>
     *   <li>All grouping columns have a {@link RolapSchema.PhysRealColumn}
     *       expression and either live on the fact table or hang off it
     *       via a single-hop dimension join (one {@link
     *       RolapSchema.PhysLink}).</li>
     *   <li>All column predicates are either null (wildcard) or a single
     *       {@link ValueColumnPredicate}.</li>
     * </ul>
     * Anything else throws {@link UnsupportedTranslation}.
     */
    public static PlannerRequest fromSegmentLoad(Object segmentLoadContext) {
        if (!(segmentLoadContext instanceof GroupingSetsList)) {
            SEGMENT_LOAD_UNSUPPORTED_COUNT.incrementAndGet();
            UNSUPPORTED_COUNT.incrementAndGet();
            throw new UnsupportedTranslation(
                "CalcitePlannerAdapters.fromSegmentLoad: expected "
                + "GroupingSetsList context; got "
                + (segmentLoadContext == null
                    ? "null"
                    : segmentLoadContext.getClass().getName()));
        }
        return fromSegmentLoad(
            (GroupingSetsList) segmentLoadContext,
            java.util.Collections.<StarPredicate>emptyList());
    }

    /**
     * Typed entry-point for {@link #fromSegmentLoad(Object)}. Takes the
     * loader-supplied {@link GroupingSetsList} and any compound
     * predicates, returns a {@link PlannerRequest} modelling the
     * equivalent single-grouping-set scan/aggregate, or throws
     * {@link UnsupportedTranslation} if the shape is unsupported.
     */
    public static PlannerRequest fromSegmentLoad(
        GroupingSetsList groupingSetsList,
        List<StarPredicate> compoundPredicateList)
    {
        try {
            return translateSegmentLoad(
                groupingSetsList, compoundPredicateList);
        } catch (UnsupportedTranslation ex) {
            SEGMENT_LOAD_UNSUPPORTED_COUNT.incrementAndGet();
            UNSUPPORTED_COUNT.incrementAndGet();
            throw ex;
        }
    }

    private static PlannerRequest translateSegmentLoad(
        GroupingSetsList groupingSetsList,
        List<StarPredicate> compoundPredicateList)
    {
        if (groupingSetsList == null) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: null GroupingSetsList");
        }
        if (groupingSetsList.useGroupingSets()) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: GROUPING SETS rollup not yet supported");
        }
        List<GroupingSet> groupingSets = groupingSetsList.getGroupingSets();
        if (groupingSets.size() != 1) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: expected exactly 1 grouping set, got "
                + groupingSets.size());
        }
        GroupingSet gs = groupingSets.get(0);
        RolapStar star = groupingSetsList.getStar();
        RolapStar.Table factTable = star.getFactTable();
        String factName = realTableName(factTable);
        if (factName == null) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: fact table is not a PhysTable");
        }

        PlannerRequest.Builder b = PlannerRequest.builder(factName);

        // Track joined dimension aliases so we don't emit duplicate joins
        // if two grouping columns share the same dim. For snowflake
        // multi-hop chains (Task I) this holds every intermediate edge we
        // have already stitched into the request.
        java.util.Set<String> joinedAliases = new java.util.LinkedHashSet<>();
        joinedAliases.add(factTable.getAlias());

        RolapStar.Column[] columns = gs.getColumns();
        StarColumnPredicate[] predicates = gs.getPredicates();
        if (columns.length != predicates.length) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: columns/predicates arity mismatch");
        }

        // 1) Grouping columns + their joins + equality filters from
        //    per-column predicates.
        for (int i = 0; i < columns.length; i++) {
            RolapStar.Column col = columns[i];
            RolapSchema.PhysColumn expr = col.getExpression();
            if (!(expr instanceof RolapSchema.PhysRealColumn)) {
                throw new UnsupportedTranslation(
                    "fromSegmentLoad: non-real grouping column expression "
                    + expr);
            }
            RolapStar.Table colTable = col.getTable();
            String colTableAlias = colTable.getAlias();
            String colName = ((RolapSchema.PhysRealColumn) expr).name;

            // If the column hangs off a dim table, ensure every edge from
            // the fact to that table has been stitched into the request.
            // Task I: snowflake multi-hop chains (path length > 2).
            if (colTable != factTable) {
                ensureJoinedChain(b, factTable, colTable, joinedAliases);
            }

            b.addGroupBy(
                new PlannerRequest.Column(colTableAlias, colName));

            // Per-column predicate → filter(s).
            StarColumnPredicate p = predicates[i];
            if (p == null) {
                continue;
            }
            PlannerRequest.Column filterCol =
                new PlannerRequest.Column(colTableAlias, colName);
            if (addColumnPredicateFilters(b, filterCol, p)) {
                // universalFalse wins; short-circuit all remaining work.
                b.universalFalse(true);
            }
        }

        // 1b) Compound predicates (AND/OR across columns). Translated as
        //    per-child filters appended to the request. We route each leaf
        //    predicate's column back to its table alias via the RolapStar.
        if (compoundPredicateList != null
            && !compoundPredicateList.isEmpty())
        {
            // Ensure joins are added for any dim table referenced by a
            // compound predicate before filters are emitted against it.
            java.util.Set<RolapStar.Table> compoundTables =
                collectCompoundTables(compoundPredicateList, star);
            for (RolapStar.Table t : compoundTables) {
                if (t != factTable) {
                    ensureJoinedChain(b, factTable, t, joinedAliases);
                }
            }
            for (StarPredicate sp : compoundPredicateList) {
                if (addCompoundFilters(b, sp)) {
                    b.universalFalse(true);
                }
            }
        }

        // 2) Measures.
        List<Segment> segments = gs.getSegments();
        if (segments.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: no segments (no measures)");
        }

        // #107 weighted bridge: if this load groups by a weighted bridge
        // dimension (a <BridgeLink> with a weightColumn), every measure is
        // allocated by the bridge weight — SUM(measure × weight) — rather
        // than full-counted. The bridge table is already joined (step 1
        // stitched the fact→bridge→dim chain), so the weight column is in
        // scope for the arithmetic.
        RolapSchema.PhysColumn bridgeWeight =
            findBridgeWeightColumn(columns, segments, star);

        // #103 symmetric aggregate: a full-count bridge (no weight) fans out
        // over the bridge join, so when this load groups by a bridge-reached
        // column the renderer must de-duplicate on the fact grain before
        // summing — otherwise a fact row shared by several owners in the
        // same group is double-counted (correct at the leaf today, wrong
        // once rolled up to an intermediate bridge level). Weighted bridges
        // roll up additively and never need this.
        if (bridgeWeight == null) {
            RolapSchema.PhysColumn grain = findBridgeFanoutGrain(columns);
            if (grain instanceof RolapSchema.PhysRealColumn) {
                b.symmetricGrainColumn(
                    new PlannerRequest.Column(
                        grain.relation.getAlias(),
                        ((RolapSchema.PhysRealColumn) grain).name));
            }
        }

        // #119 measure-level distinct grain: a SECOND, bridge-independent way
        // to pin PlannerRequest.symmetricGrainColumn. When a measure declares
        // its own de-dup key (distinctKeyColumn — the native form of LookML
        // sum_distinct / average_distinct on a sql_distinct_key), the
        // aggregation must de-duplicate the operand on that key before
        // summing/averaging, exactly as the #103 bridge path does, but driven
        // by the measure declaration rather than join topology. We reuse the
        // identical emitSymmetricAggregate machinery downstream — the only new
        // surface is setting the grain here from the measure key. The
        // symmetric grain is request-wide and applies the DISTINCT to every
        // measure operand, so we fail closed (UnsupportedTranslation → the
        // load is not pushed down) unless the load is homogeneous: every
        // measure in it declares the SAME distinct key, and no plain measure
        // is mixed in (de-duping a plain SUM on someone else's key would be
        // silently wrong). A heterogeneous load is split into per-measure
        // segments by the caller, each of which is homogeneous.
        if (bridgeWeight == null) {
            applyMeasureLevelDistinctGrain(b, segments);
        }
        // #107 weighted bridge: scale every measure's operand by this
        // bridge weight column — SUM(operand × weight) — whatever the
        // measure's shape (real column, CASE, arithmetic, literal). Null for
        // full-count bridges and non-bridge loads. Resolved once here, then
        // attached to each base measure below via Measure.weighted(...).
        PlannerRequest.Column weightCol = null;
        if (bridgeWeight instanceof RolapSchema.PhysRealColumn) {
            RolapSchema.PhysRealColumn wc =
                (RolapSchema.PhysRealColumn) bridgeWeight;
            weightCol = new PlannerRequest.Column(
                wc.relation.getAlias(), wc.name);
        }
        // #112 currency conversion: if this load includes a converted measure,
        // join the rate table with the effective-date band and record each
        // converted measure's rate column so its operand is multiplied by the
        // rate below — SUM(measure × rate). The band join is 1:1 (one rate row
        // per fact row, non-overlapping intervals), so a plain measure in the
        // same load is unaffected; only the converted measure is weighted.
        java.util.Map<String, PlannerRequest.Column> currencyRateByMeasure =
            new java.util.LinkedHashMap<String, PlannerRequest.Column>();
        java.util.Set<String> loadMeasureNames =
            new java.util.HashSet<String>();
        for (Segment s : segments) {
            loadMeasureNames.add(s.aggMeasure.getName());
        }
        java.util.Set<String> joinedRateAliases =
            new java.util.HashSet<String>();
        for (RolapMeasureGroup mg : touchedMeasureGroups(segments, star)) {
            for (RolapMeasureGroup.CurrencyConversionInfo info
                : mg.getCurrencyConversions())
            {
                if (!loadMeasureNames.contains(info.convertedName)) {
                    continue;
                }
                String rateAlias = info.rateTable.getAlias();
                if (joinedRateAliases.add(rateAlias)) {
                    b.addJoin(PlannerRequest.Join.band(
                        factTable.getAlias(), rateAlias, rateAlias,
                        currencyRealColName(info.factCurrencyColumn),
                        currencyRealColName(info.rateCurrencyColumn),
                        currencyRealColName(info.factDateColumn),
                        currencyRealColName(info.validFromColumn),
                        currencyRealColName(info.validToColumn),
                        currencyRealColName(info.rateTypeColumn),
                        info.rateType));
                }
                currencyRateByMeasure.put(info.convertedName,
                    new PlannerRequest.Column(
                        rateAlias, currencyRealColName(info.rateColumn)));
            }
        }
        // Map from RolapStar.Measure → its alias in the request, used
        // when resolving a pushable calc's base-measure references below.
        java.util.Map<RolapStar.Measure, String> starMeasureAliases =
            new java.util.LinkedHashMap<>();
        for (int i = 0; i < segments.size(); i++) {
            RolapStar.Measure m = segments.get(i).aggMeasure;
            if (m.getTable() != factTable) {
                throw new UnsupportedTranslation(
                    "fromSegmentLoad: measure not on fact table: "
                    + m.getName());
            }
            RolapSchema.PhysColumn rawExpr = m.getExpression();
            RolapSchema.PhysColumn mexpr = unwrapToRealColumn(rawExpr);
            String alias = "m" + i;
            AggOp op = mapAggregator(m.getAggregator());

            // Build the base measure in its natural shape; weighting (if
            // any) is applied uniformly afterwards so calc-column measures
            // weight just like plain ones.
            PlannerRequest.Measure base;
            if (rawExpr == null) {
                // Synthetic/null-expression measure. SUM(NULL) is NULL,
                // which is the right "no value" answer for SUM/MIN/MAX.
                //
                // COUNT is different, and getting it wrong is silent: a
                // column-less <Measure aggregator='count'/> is a FACT COUNT
                // — count the rows — but COUNT(NULL) is 0, not the row
                // count. The measure came back as 0 for every cell while
                // legacy answered 86,837. Aggregate a non-null literal
                // instead, which is COUNT(*) by another spelling.
                //
                // A DISTINCT count always carries a column (you cannot
                // distinct-count "the rows"), so it keeps the NULL operand
                // rather than silently counting 1.
                final Object nullExprOperand =
                    op.fn == PlannerRequest.AggFn.COUNT && !op.distinct
                        ? Integer.valueOf(1)
                        : PlannerRequest.Measure.NULL_LITERAL;
                base = new PlannerRequest.Measure(
                    op.fn,
                    new PlannerRequest.Column(factTable.getAlias(), alias),
                    alias, op.distinct, nullExprOperand);
            } else if (mexpr instanceof RolapSchema.PhysRealColumn) {
                String mcol = ((RolapSchema.PhysRealColumn) mexpr).name;
                if (op.fn == PlannerRequest.AggFn.PERCENTILE_CONT) {
                    // #104: PERCENTILE_CONT(fraction) WITHIN GROUP
                    //       (ORDER BY mcol).
                    base = PlannerRequest.Measure.percentile(
                        alias,
                        new PlannerRequest.Column(factTable.getAlias(), mcol),
                        op.percentileFraction);
                } else {
                    base = new PlannerRequest.Measure(
                        op.fn,
                        new PlannerRequest.Column(factTable.getAlias(), mcol),
                        alias, op.distinct);
                }
            } else if (literalCalcValue(m.getExpression())
                != UNRESOLVED_LITERAL)
            {
                // Calc-column that's a pure literal (e.g.
                // <CalculatedColumnDef><SQL>0</SQL>).
                Object lit = literalCalcValue(m.getExpression());
                base = new PlannerRequest.Measure(
                    op.fn,
                    new PlannerRequest.Column(factTable.getAlias(), alias),
                    alias, op.distinct,
                    lit == null
                        ? PlannerRequest.Measure.NULL_LITERAL : lit);
            } else if (caseExprFromCalc(
                m.getExpression(), factTable.getAlias()) != null)
            {
                // Calc-column shaped like FoodMart Promotion Sales:
                // case when COL = LIT then LIT else COL end.
                base = new PlannerRequest.Measure(
                    op.fn,
                    new PlannerRequest.Column(factTable.getAlias(), alias),
                    alias, op.distinct, null,
                    caseExprFromCalc(
                        m.getExpression(), factTable.getAlias()));
            } else if (arithExprFromCalc(
                m.getExpression(), factTable.getAlias()) != null)
            {
                // Calc-column shaped like warehouse_profit: lhs <op> rhs.
                base = new PlannerRequest.Measure(
                    op.fn,
                    new PlannerRequest.Column(factTable.getAlias(), alias),
                    alias, op.distinct, null, null,
                    arithExprFromCalc(
                        m.getExpression(), factTable.getAlias()));
            } else {
                String shape = "";
                if (m.getExpression()
                    instanceof RolapSchema.PhysCalcColumn)
                {
                    try {
                        shape = " [sql=" + m.getExpression().toSql() + "]";
                    } catch (RuntimeException ignored) {
                        // best-effort
                    }
                }
                throw new UnsupportedTranslation(
                    "fromSegmentLoad: non-real measure expression "
                    + mexpr + shape);
            }

            // #112: a converted measure is multiplied by its rate column;
            // otherwise a bridge-weighted measure by the bridge weight; else
            // the base measure unchanged. (A converted measure is never also
            // bridge-weighted.)
            PlannerRequest.Column rateForThis =
                currencyRateByMeasure.get(m.getName());
            PlannerRequest.Column weight =
                rateForThis != null ? rateForThis : weightCol;
            b.addMeasure(
                weight != null
                    ? PlannerRequest.Measure.weighted(base, weight)
                    : base);
            starMeasureAliases.put(m, alias);
        }

        // 3) Computed (calc) measures from the per-query registry. For
        //    each pushable calc whose base measures are a subset of the
        //    segment-load's measures, emit a ComputedMeasure so the
        //    planner renders it as a post-aggregate projection.
        //
        //    Task T.1: runtime-hook path. If the registry is empty (no
        //    calcs, or non-calcite backend) this loop is a no-op.
        int calcIdx = 0;
        for (CalcPushdownRegistry.Entry entry
            : CalcPushdownRegistry.active())
        {
            ArithmeticCalcAnalyzer.Classification cls =
                (entry.classification != null)
                    ? entry.classification
                    : ArithmeticCalcAnalyzer.classify(
                        entry.expression,
                        java.util.Collections.<Member>emptySet());
            if (!cls.isPushable()) {
                continue;
            }
            java.util.Map<Object, String> refs =
                new java.util.LinkedHashMap<>();
            boolean allMatched = true;
            for (Member base : cls.baseMeasures) {
                if (!(base instanceof
                        mondrian.rolap.RolapStoredMeasure))
                {
                    allMatched = false;
                    break;
                }
                RolapStar.Measure starM =
                    ((mondrian.rolap.RolapStoredMeasure) base)
                        .getStarMeasure();
                String al = starMeasureAliases.get(starM);
                if (al == null) {
                    // The calc depends on a base measure not present in
                    // this segment load. Skip — the evaluator will
                    // compute it from its own segment loads as usual.
                    allMatched = false;
                    break;
                }
                refs.put(base, al);
            }
            if (!allMatched) {
                continue;
            }
            String calcAlias = "c" + (calcIdx++);
            b.addComputedMeasure(
                new PlannerRequest.ComputedMeasure(
                    calcAlias, entry.expression, refs));
        }

        attachParamContext(b);

        // #106: predicate-based row security. After all functional filters are
        // in place and before the aggregate is built (req.filters are applied
        // below the Aggregate in CalciteSqlPlanner.planRel), inject one filter
        // per applicable predicate grant on the real fact column. This is the
        // single chokepoint every Calcite fact aggregation flows through, so
        // the restriction cannot be bypassed; a missing/empty bound value
        // fails closed (zero rows) rather than scanning unrestricted.
        injectPredicateGrants(b, segments, star);

        // #107 Vector 2b: member/hierarchy row-security on a BRIDGE
        // (many-to-many) dimension must constrain the bridge fan-out FACT
        // aggregation — not merely the member axis read. Without this, a
        // full-count bridge leaks fact totals over accounts owned only by
        // hidden members ([All]/rollups reflect hidden owners). Injected at
        // the same chokepoint as the predicate grants, after the functional
        // joins/filters are in place; fails closed (zero rows) if access
        // cannot be resolved.
        injectBridgeMemberGrants(
            b, segments, star, factTable, joinedAliases);

        return b.build();
    }

    /**
     * #106: the fully-qualified measure-group identity used to key predicate
     * grants — {@code cubeName + '.' + measureGroupName}. MUST mirror
     * {@code RolapSchemaLoader.predicateGrantKey} so a grant declared at load
     * time matches the live measure group at inject time.
     */
    private static String predicateGrantKey(
        String cubeName, String measureGroupName)
    {
        return cubeName + "." + measureGroupName;
    }

    /**
     * #106: inject predicate-based row-security filters for this segment load.
     *
     * <p>Resolves the active role off the current {@link mondrian.server.Locus}
     * and, for every measure group this load touches, applies each declared
     * {@link mondrian.olap.PredicateGrant} as an EQ/IN filter on its real fact
     * column. The filter's value is bound to a #105 query-context parameter and
     * resolved at the single render seam, so a raw string never reaches SQL.
     *
     * <p>Fail-closed contract: if a grant applies but its bound parameter is
     * undeclared (no value in the request's parameter context), the whole load
     * is forced to {@code universalFalse} (zero rows) — never unrestricted. For
     * a declared-but-empty value the render seam emits a universally-false
     * predicate (see {@code CalciteSqlPlanner.filterRex}).
     *
     * <p>No-op (the overwhelmingly common case) when there is no active role,
     * the role declares no predicate grants, or no touched measure group is
     * secured.
     */
    private static void injectPredicateGrants(
        PlannerRequest.Builder b,
        List<Segment> segments,
        RolapStar star)
    {
        if (roleContextUnavailable()) {
            throw new mondrian.olap.MondrianException(
                "Row-security: cannot determine the active role (no Locus on "
                + "this thread), so a <PredicateGrant> filter cannot be "
                + "injected; refusing to build an unrestricted fact "
                + "aggregation.");
        }
        mondrian.olap.Role role = activeRole();
        if (role == null || !role.hasPredicateGrants()) {
            return;
        }
        mondrian.calcite.QueryParameterContext paramContext =
            activeParamContext();

        // Resolve every distinct measure group this load touches (a UNION
        // fan-out across measure groups lands here arm-by-arm, so each arm
        // independently gets its own grant's filter).
        for (RolapMeasureGroup mg : touchedMeasureGroups(segments, star)) {
            String key = predicateGrantKey(mg.getCube().getName(), mg.getName());
            for (mondrian.olap.PredicateGrant grant
                : role.getPredicateGrants(key))
            {
                applyPredicateGrant(b, mg, grant, paramContext);
            }
        }
    }

    /**
     * #106 cache isolation: a stable string capturing the active role's
     * resolved predicate-grant value(s) for the measure group owning
     * {@code measure}, or {@code ""} when the load is unsecured.
     *
     * <p>This string is folded into the segment header's compound-predicate
     * list (which feeds {@code SegmentHeader.getUniqueID()}), so a segment
     * cached for user A (parameter=1) gets a different cache identity from
     * user B's (parameter=2) — preventing cross-user cache bleed. An unbound
     * parameter yields a distinct {@code <unbound>} marker so a fail-closed
     * (zero-row) segment is never served to a user whose parameter IS bound.
     *
     * @param measure the segment's star measure
     * @param star the segment's star
     * @return a deterministic per-user security key, or {@code ""} if unsecured
     */
    public static String predicateSecurityCacheKey(
        RolapStar.Measure measure, RolapStar star)
    {
        mondrian.olap.Role role = activeRole();
        if (role == null || measure == null) {
            return "";
        }
        String cubeName = measure.getCubeName();
        if (cubeName == null) {
            return "";
        }
        mondrian.olap.Cube cube = star.getSchema().lookupCube(cubeName, false);
        if (!(cube instanceof RolapCube)) {
            return "";
        }
        mondrian.calcite.QueryParameterContext paramContext =
            activeParamContext();
        StringBuilder sb = new StringBuilder();
        final boolean hasPredicateGrants = role.hasPredicateGrants();
        for (RolapMeasureGroup mg : ((RolapCube) cube).getMeasureGroups()) {
            if (!measureGroupOwnsMeasure(mg, measure)) {
                continue;
            }
            if (hasPredicateGrants) {
                String key =
                    predicateGrantKey(mg.getCube().getName(), mg.getName());
                for (mondrian.olap.PredicateGrant grant
                    : role.getPredicateGrants(key))
                {
                    sb.append("|pg:").append(grant.getColumn())
                        .append(':').append(grant.getOperator()).append('=');
                    appendResolvedGrantValue(sb, grant, paramContext);
                }
            }
            // #107: fold the active role's bridge member-grant constraint for
            // this measure group into the SAME key, so a bridge [All]/aggregate
            // whose VALUE depends on the role's visible-member set is never
            // cross-served to a role with a different visible set (cross-role
            // bleed). The #107 SQL fix (applyBridgeMemberGrant) constrains the
            // fan-out below the aggregate but does NOT touch cache identity;
            // this closes that residual. Contributes nothing when the role
            // grants ALL access (or the MG has no bridge), keeping unsecured
            // keys byte-identical.
            appendBridgeMemberGrantKey(sb, mg, role);
        }
        return sb.toString();
    }

    /**
     * #107 cache isolation: append a DETERMINISTIC representation of the active
     * role's visible bridge-member-key SET (per restricted bridge dimension on
     * {@code mg}) to the security cache key. Mirrors EXACTLY the decision logic
     * of {@link #applyBridgeMemberGrant} so cache identity tracks the segment
     * VALUE the SQL constraint produces:
     *
     * <ul>
     *   <li><b>ALL access</b> (or no bridge): contributes nothing — the SQL
     *       path applies no constraint, so the value is identical to an
     *       unsecured load and may safely share its cache slot.</li>
     *   <li><b>Restricted (CUSTOM)</b>: contributes a stable, SORTED list of
     *       the role's visible member keys — two roles with the SAME visible
     *       set share the segment; different sets get distinct identities.</li>
     *   <li><b>None visible / deny / unresolvable</b>: a distinct
     *       {@code <deny>} marker — the SQL path fails closed (zero rows), and
     *       this marker keeps that fail-closed segment from ever being served
     *       to (or from) a role with visible members.</li>
     * </ul>
     */
    private static void appendBridgeMemberGrantKey(
        StringBuilder sb,
        RolapMeasureGroup mg,
        mondrian.olap.Role role)
    {
        if (mg.getBridgeDimensions().isEmpty()) {
            return;
        }
        mondrian.olap.SchemaReader reader = activeSchemaReader();
        for (RolapCubeDimension bridgeDim : mg.getBridgeDimensions()) {
            RolapMeasureGroup.BridgeInfo info = mg.getBridgeInfo(bridgeDim);
            if (info == null) {
                continue;
            }
            // Resolve the securing hierarchy exactly as applyBridgeMemberGrant.
            java.util.List<mondrian.olap.Hierarchy> restrictedList =
                new java.util.ArrayList<>();
            boolean anyNone = false;
            for (mondrian.olap.Hierarchy h : bridgeDim.getHierarchies()) {
                mondrian.olap.Access a = role.getAccess(h);
                if (a == mondrian.olap.Access.NONE) {
                    anyNone = true;
                } else if (a != mondrian.olap.Access.ALL) {
                    restrictedList.add(h);
                }
            }
            if (restrictedList.isEmpty()) {
                if (anyNone) {
                    // Entire bridge dimension hidden → SQL fails closed.
                    sb.append("|bmg:")
                        .append(mg.getCube().getName()).append('.')
                        .append(mg.getName()).append(':')
                        .append(bridgeDim.getName()).append("=<deny>");
                }
                // ALL access everywhere → unsecured → contribute nothing.
                continue;
            }
            // Restricted hierarchy: append the visible member-key set (or a
            // deny marker when it cannot be resolved / is empty), matching the
            // SQL path's fail-closed semantics.
            sb.append("|bmg:")
                .append(mg.getCube().getName()).append('.')
                .append(mg.getName()).append(':')
                .append(bridgeDim.getName()).append('=');
            for (mondrian.olap.Hierarchy restricted : restrictedList) {
                java.util.List<Object> visibleKeys = reader == null
                    ? null
                    : visibleBridgeKeyValues(restricted, role, reader);
                if (visibleKeys == null || visibleKeys.isEmpty()) {
                    // null → unresolvable (SQL denies); empty → no visible
                    // members (SQL denies). Either way a distinct fail-closed
                    // marker.
                    sb.append("<deny>");
                    continue;
                }
                sb.append(encodeVisibleKeySet(visibleKeys));
            }
        }
    }

    /**
     * Encodes a role's visible bridge member-key set into a deterministic,
     * collision-resistant string for the segment cache key. Two DISTINCT
     * visible sets must never encode to the same string, or a segment computed
     * for one role could be served to another (cross-role bleed, #107).
     *
     * <p>Each key is rendered type-discriminated and length-framed
     * ({@code <class>#<len>:<value>}) before sorting, so neither a type
     * difference ({@code Long 1} vs {@code String "1"}) nor a value containing
     * the join delimiter ({@code ["a","b"]} vs the single key {@code "a, b"})
     * can collapse two distinct sets onto one cache identity — the failure modes
     * of the previous {@code String.valueOf} + {@code List.toString} encoding.
     * Sorted for an identity independent of member enumeration order.
     */
    static String encodeVisibleKeySet(java.util.List<Object> visibleKeys) {
        java.util.List<String> tokens =
            new java.util.ArrayList<String>(visibleKeys.size());
        for (Object k : visibleKeys) {
            String cls = k == null ? "null" : k.getClass().getName();
            String val = String.valueOf(k);
            tokens.add(cls + "#" + val.length() + ":" + val);
        }
        java.util.Collections.sort(tokens);
        return tokens.toString();
    }

    /** #106: append the resolved value(s) of a predicate grant to the cache
     *  key, or an {@code <unbound>} marker when the parameter is not bound. */
    private static void appendResolvedGrantValue(
        StringBuilder sb,
        mondrian.olap.PredicateGrant grant,
        mondrian.calcite.QueryParameterContext paramContext)
    {
        if (paramContext == null
            || !paramContext.isSupplied(grant.getParameter()))
        {
            sb.append("<unbound>");
            return;
        }
        try {
            if (grant.getOperator()
                == mondrian.olap.PredicateGrant.Operator.IN)
            {
                sb.append(
                    encodeVisibleKeySet(
                        paramContext.resolveList(grant.getParameter())));
            } else {
                // Framed with its length: a value must not look like the
                // start of the next grant.
                sb.append(
                    encodeVisibleKeySet(
                        java.util.Collections.singletonList(
                            paramContext.resolve(grant.getParameter()))));
            }
        } catch (RuntimeException ex) {
            // A validation failure here must NOT collide with a valid key;
            // use a distinct marker so the failing user gets their own slot.
            sb.append("<invalid>");
        }
    }

    /**
     * #106 fail-closed guard: whether the active role places any predicate
     * grant on a measure group this segment load touches. The legacy Mondrian
     * SQL generator knows nothing about predicate grants, so a silent fallback
     * for a secured load would drop the security filter (data leak). The
     * SegmentLoader consults this and refuses to fall back when it returns
     * {@code true} — failing the load closed instead.
     *
     * @param segments the load's segments
     * @param star the load's star
     * @return {@code true} if at least one touched measure group is predicate-
     *     secured for the active role
     */
    public static boolean isPredicateSecuredLoad(
        List<Segment> segments, RolapStar star)
    {
        if (roleContextUnavailable()) {
            // Identity unknown: report SECURED so every caller refuses to
            // serve this load through a generator that cannot enforce the
            // grant, rather than concluding it is unrestricted.
            return true;
        }
        mondrian.olap.Role role = activeRole();
        if (role == null || !role.hasPredicateGrants()) {
            return false;
        }
        for (RolapMeasureGroup mg : touchedMeasureGroups(segments, star)) {
            String key = predicateGrantKey(mg.getCube().getName(), mg.getName());
            if (!role.getPredicateGrants(key).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * #107 fail-closed: whether a segment load touches a BRIDGE (many-to-many)
     * measure group whose bridge dimension the active role restricts by a
     * {@code <MemberGrant>}/{@code <HierarchyGrant>}. The bridge member-grant
     * row-security filter ({@link #applyBridgeMemberGrant}) is injected ONLY in
     * the Calcite SQL path; the legacy generator emits the fan-out join with no
     * member filter and silently leaks fact rows owned only by hidden members.
     * Mirrors the "securing hierarchy" detection in {@code applyBridgeMemberGrant}:
     * a hierarchy whose access is anything other than ALL (CUSTOM or NONE) means
     * the bridge is secured for this user and the load can only be served
     * correctly by Calcite.
     *
     * @param segments the load's segments
     * @param star the star
     * @return {@code true} if any touched bridge measure group is secured for
     *     the active role and must not fall back to the legacy generator
     */
    /** #112: the real column name of a physical column, or fail-closed. */
    private static String currencyRealColName(RolapSchema.PhysColumn c) {
        if (c instanceof RolapSchema.PhysRealColumn) {
            return ((RolapSchema.PhysRealColumn) c).name;
        }
        throw new UnsupportedTranslation(
            "CurrencyConversion: column is not a real column: " + c);
    }

    /**
     * #112: whether this load includes a measure produced by a
     * {@code <CurrencyConversion>}. Such a load can only be served by the
     * Calcite path (the rate band join + multiply); the legacy generator would
     * emit {@code SUM(measure)} without the conversion. Read by the
     * {@link mondrian.rolap.agg.SegmentLoader} fail-closed gate.
     */
    public static boolean touchesCurrencyConversion(
        List<Segment> segments, RolapStar star)
    {
        java.util.Set<String> names = new java.util.HashSet<String>();
        for (Segment s : segments) {
            names.add(s.aggMeasure.getName());
        }
        for (RolapMeasureGroup mg : touchedMeasureGroups(segments, star)) {
            for (RolapMeasureGroup.CurrencyConversionInfo info
                : mg.getCurrencyConversions())
            {
                if (names.contains(info.convertedName)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean isBridgeMemberSecuredLoad(
        List<Segment> segments, RolapStar star)
    {
        if (roleContextUnavailable()) {
            // Identity unknown — fail closed, as isPredicateSecuredLoad does.
            return true;
        }
        mondrian.olap.Role role = activeRole();
        if (role == null) {
            return false;
        }
        for (RolapMeasureGroup mg : touchedMeasureGroups(segments, star)) {
            for (RolapCubeDimension bridgeDim : mg.getBridgeDimensions()) {
                if (mg.getBridgeInfo(bridgeDim) == null) {
                    continue;
                }
                for (mondrian.olap.Hierarchy h : bridgeDim.getHierarchies()) {
                    if (role.getAccess(h) != mondrian.olap.Access.ALL) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * #90 divergence-guard correctness gate: whether a segment load carries a
     * Calcite-only-<em>correct</em> AGGREGATION whose legacy SQL does NOT throw
     * but instead RUNS and returns a different-by-design number. For these the
     * parity guard ({@link mondrian.rolap.agg.SegmentLoader}) MUST NOT run the
     * legacy comparison: legacy emits a plain aggregate that ignores the
     * Calcite-only semantics, so the comparison would record a FALSE
     * {@code mondrian.calcite.divergence} (and, in strict mode, THROW on a
     * correct result). The guard's "legacy threw → skip" path does NOT cover
     * these because legacy does not throw — it silently mis-aggregates.
     *
     * <p>Returns {@code true} when ANY segment's measure is:
     * <ul>
     *   <li><b>#119 measure-level distinct grain</b> — a measure with a
     *       non-null {@code distinctKeyColumn}
     *       ({@link mondrian.rolap.RolapStar.Measure#getDistinctKeyColumn()}).
     *       Legacy emits a plain {@code SUM(col)} (no DISTINCT de-dup), e.g.
     *       950 while Calcite correctly returns the de-duped 450.</li>
     *   <li><b>#104 median / percentile</b> — a non-additive aggregator
     *       ({@link mondrian.rolap.RolapAggregator.PercentileAggregator},
     *       covering both {@code median} and {@code percentile}); legacy may
     *       emit different/invalid SQL.</li>
     * </ul>
     *
     * <p>The #103/#107 bridge / symmetric-grain fan-out case is intentionally
     * NOT detected here: the symmetric grain is derived during translation from
     * the load's column list + join topology and is not cheaply available at
     * the SegmentLoader call site without re-running translation. Bridge legacy
     * SQL <em>refuses</em> (throws) to express the fan-out, so the guard's
     * existing "legacy threw → not comparable → skip" path already covers it.
     *
     * <p>Conservative by design: when in doubt, SKIP. A missed comparison is
     * harmless; a false divergence is not. See #90/#119/#104/#103.
     *
     * @param segments the load's segments
     * @return {@code true} if any segment carries a Calcite-only-correct
     *     aggregation (distinct grain or median/percentile)
     */
    public static boolean isCalciteOnlyAggregation(List<Segment> segments) {
        if (segments == null) {
            return false;
        }
        for (Segment seg : segments) {
            RolapStar.Measure m = seg.aggMeasure;
            if (m == null) {
                continue;
            }
            // #119: measure-level distinct grain — legacy SUM ignores the
            // de-dup and over-counts the fan-out.
            if (m.getDistinctKeyColumn() != null) {
                return true;
            }
            // #104: non-additive median / percentile leaf aggregate. Use the
            // engine's own type marker rather than string-matching the name.
            if (m.getAggregator()
                instanceof RolapAggregator.PercentileAggregator)
            {
                return true;
            }
        }
        return false;
    }

    /**
     * #106: apply a single predicate grant as a filter on the measure group's
     * real fact column. Fails closed (universalFalse) when the bound parameter
     * is not declared in the request's parameter context.
     */
    private static void applyPredicateGrant(
        PlannerRequest.Builder b,
        RolapMeasureGroup mg,
        mondrian.olap.PredicateGrant grant,
        mondrian.calcite.QueryParameterContext paramContext)
    {
        // Fail closed: an undeclared parameter means we cannot bind a value,
        // so admit zero rows rather than leaving the fact unrestricted.
        if (paramContext == null
            || !paramContext.isSupplied(grant.getParameter()))
        {
            b.universalFalse(true);
            return;
        }
        // The grant column was validated at load time as a real fact column on
        // this measure group's fact relation; resolve its physical name now.
        RolapSchema.PhysRelation factRelation = mg.getFactRelation();
        RolapSchema.PhysColumn col =
            factRelation.getColumn(grant.getColumn(), false);
        if (!(col instanceof RolapSchema.PhysRealColumn)) {
            // Defensive: should never happen (load-time validation). Fail
            // closed rather than emit an unsecured load.
            b.universalFalse(true);
            return;
        }
        PlannerRequest.Column filterCol = new PlannerRequest.Column(
            factRelation.getAlias(),
            ((RolapSchema.PhysRealColumn) col).name);
        switch (grant.getOperator()) {
        case IN:
            b.addFilter(
                PlannerRequest.Filter.boundToParamIn(
                    filterCol, grant.getParameter()));
            break;
        case EQ:
        default:
            b.addFilter(
                PlannerRequest.Filter.boundToParam(
                    filterCol, grant.getParameter()));
            break;
        }
    }

    /**
     * #106: the distinct measure groups whose fact rows this segment load
     * aggregates. Resolved from the segments' star measures via the owning
     * cube — the same cube-resolution path #107's weighted-bridge code uses.
     */
    private static java.util.Set<RolapMeasureGroup> touchedMeasureGroups(
        List<Segment> segments, RolapStar star)
    {
        java.util.Set<RolapMeasureGroup> out =
            new java.util.LinkedHashSet<RolapMeasureGroup>();
        for (Segment s : segments) {
            if (s.aggMeasure == null) {
                continue;
            }
            String cubeName = s.aggMeasure.getCubeName();
            if (cubeName == null) {
                continue;
            }
            mondrian.olap.Cube cube =
                star.getSchema().lookupCube(cubeName, false);
            if (!(cube instanceof RolapCube)) {
                continue;
            }
            // A star is keyed by fact table and may back several measure
            // groups; the segment's measure expression lives on exactly one,
            // so match by the measure's fact column membership.
            for (RolapMeasureGroup mg : ((RolapCube) cube).getMeasureGroups()) {
                if (measureGroupOwnsMeasure(mg, s.aggMeasure)) {
                    out.add(mg);
                }
            }
        }
        return out;
    }

    /**
     * #106: whether {@code mg}'s fact relation is the table the star measure's
     * expression reads from — i.e. this measure group owns the measure.
     */
    private static boolean measureGroupOwnsMeasure(
        RolapMeasureGroup mg, RolapStar.Measure measure)
    {
        RolapSchema.PhysColumn expr = measure.getExpression();
        if (expr == null) {
            // Synthetic measure (e.g. fact-count) — attribute to mg by table.
            return measure.getTable() != null
                && measure.getTable().getRelation() == mg.getFactRelation();
        }
        return expr.relation == mg.getFactRelation();
    }

    /**
     * #106 SECURITY: whether the caller's role cannot be determined AT ALL,
     * because no {@link mondrian.server.Locus} is active on this thread.
     *
     * <p>This is deliberately distinct from {@link #activeRole} returning
     * {@code null}. "There is a Locus and its connection carries no role" is
     * a legitimately unsecured read. "There is no Locus" is UNKNOWN — and a
     * row-security decision taken on unknown identity must fail closed, never
     * fall through to "not secured".
     *
     * <p>Before {@code Locus.peekOrNull} existed, {@code Locus.peek()} threw
     * on an empty stack, so these paths failed loudly by accident. Making the
     * lookup null-safe turned that into a silent "no role" — i.e. no filter
     * injected and no gate raised. Hence this explicit check.
     */
    private static boolean roleContextUnavailable() {
        return mondrian.server.Locus.peekOrNull() == null;
    }

    /**
     * #106: the active query role off the current {@link mondrian.server.Locus}
     * (execution → statement → connection), or {@code null} when there is no
     * active Locus (e.g. a unit test driving the planner directly).
     *
     * <p>Callers making a SECURITY decision must consult
     * {@link #roleContextUnavailable} first: a {@code null} return conflates
     * "no role" with "no Locus", and only the former is safe to treat as
     * unsecured.
     */
    private static mondrian.olap.Role activeRole() {
        mondrian.server.Locus locus = mondrian.server.Locus.peekOrNull();
        if (locus == null
            || locus.execution == null
            || locus.execution.getMondrianStatement() == null)
        {
            return null;
        }
        mondrian.rolap.RolapConnection conn =
            locus.execution.getMondrianStatement().getMondrianConnection();
        return conn == null ? null : conn.getRole();
    }

    /**
     * #106: the active connection's resolved query-parameter context, or
     * {@code null} when there is no active Locus/connection.
     */
    private static mondrian.calcite.QueryParameterContext activeParamContext() {
        mondrian.server.Locus locus = mondrian.server.Locus.peekOrNull();
        if (locus == null
            || locus.execution == null
            || locus.execution.getMondrianStatement() == null)
        {
            return null;
        }
        mondrian.rolap.RolapConnection conn =
            locus.execution.getMondrianStatement().getMondrianConnection();
        return conn == null ? null : conn.getQueryParameterContext();
    }

    /**
     * #107 Vector 2b: the active connection's {@link SchemaReader}, scoped to
     * the live role, or {@code null} when there is no active Locus/connection.
     * Used to enumerate the role-visible members of a bridge dimension.
     */
    private static mondrian.olap.SchemaReader activeSchemaReader() {
        mondrian.server.Locus locus = mondrian.server.Locus.peekOrNull();
        if (locus == null
            || locus.execution == null
            || locus.execution.getMondrianStatement() == null)
        {
            return null;
        }
        mondrian.rolap.RolapConnection conn =
            locus.execution.getMondrianStatement().getMondrianConnection();
        return conn == null ? null : conn.getSchemaReader();
    }

    /**
     * #107 Vector 2b: enforce a role's member/hierarchy grant on a BRIDGE
     * (many-to-many) dimension by constraining the bridge fan-out FACT
     * aggregation to role-VISIBLE bridge-dimension members.
     *
     * <p>Decided semantics: only bridge rows linking to a member the role can
     * access contribute to the aggregation. An account owned only by hidden
     * members is excluded entirely (from {@code [All]}, rollups and every
     * visible member's cell); a joint account counts once via its visible
     * owner. The constraint is an IN-list on the bridge dimension's member-key
     * column, placed pre-aggregation (so it lands inside the DISTINCT fan-out
     * subquery, before the symmetric de-dup) — exactly where the #106 predicate
     * filter sits. When the load does not already group by the bridge
     * dimension (e.g. an {@code [All]} total), the fact→bridge→dimension join
     * is stitched and the fan-out grain pinned so the de-dup engages.
     *
     * <p>No-op when there is no active role, the role grants ALL access to the
     * bridge hierarchy, or no touched measure group has a full-count bridge.
     * Fails closed (zero rows) when access cannot be resolved.
     */
    private static void injectBridgeMemberGrants(
        PlannerRequest.Builder b,
        List<Segment> segments,
        RolapStar star,
        RolapStar.Table factTable,
        java.util.Set<String> joinedAliases)
    {
        if (roleContextUnavailable()) {
            throw new mondrian.olap.MondrianException(
                "Row-security: cannot determine the active role (no Locus on "
                + "this thread), so a bridge <MemberGrant> filter cannot be "
                + "injected; refusing to build an unrestricted bridge "
                + "fan-out.");
        }
        mondrian.olap.Role role = activeRole();
        if (role == null) {
            return;
        }
        mondrian.olap.SchemaReader reader = activeSchemaReader();
        if (reader == null) {
            return;
        }
        for (RolapMeasureGroup mg : touchedMeasureGroups(segments, star)) {
            // Process every measure group that has ANY bridge — full-count OR
            // weighted. A weighted bridge under a member grant leaks just as a
            // full-count one does: a hidden-only owner's full value still
            // reaches the weighted [All] (shares sum to 1 per account), so the
            // same visible-member IN-filter must constrain the fan-out.
            for (RolapCubeDimension bridgeDim : mg.getBridgeDimensions()) {
                RolapMeasureGroup.BridgeInfo info = mg.getBridgeInfo(bridgeDim);
                if (info == null) {
                    continue;
                }
                applyBridgeMemberGrant(
                    b, mg, bridgeDim, info.weighted, role, reader,
                    factTable, joinedAliases);
            }
        }
    }

    /**
     * #107 Vector 2b: apply a single bridge dimension's member grant.
     *
     * <p>Resolves the role's visible member-key values on the bridge
     * dimension's key level. ALL access → no constraint. CUSTOM/restricted →
     * an IN-list on the bridge dimension key column (joining the bridge if the
     * load does not already group by it). No visible members → fail closed
     * (zero rows).
     *
     * <p>For a <b>full-count</b> bridge the fan-out grain is also pinned so the
     * symmetric DISTINCT de-dup runs over the visible-owner bridge rows. A
     * <b>weighted</b> bridge rolls up additively (SUM of measure × weight, with
     * shares summing to 1 per account) and has no DISTINCT de-dup, so the grain
     * is NOT pinned for weighted — only the visible-member IN-filter applies.
     * Either way a hidden-only-owner account is fully excluded and a joint
     * account contributes only its visible owners' rows/shares.
     */
    private static void applyBridgeMemberGrant(
        PlannerRequest.Builder b,
        RolapMeasureGroup mg,
        RolapCubeDimension bridgeDim,
        boolean weighted,
        mondrian.olap.Role role,
        mondrian.olap.SchemaReader reader,
        RolapStar.Table factTable,
        java.util.Set<String> joinedAliases)
    {
        // A bridge dimension may expose several hierarchies (an explicit one
        // plus auto attribute hierarchies). Find the hierarchy whose access
        // the role restricts; if the role grants ALL to every hierarchy this
        // dimension is unsecured for this user → no constraint.
        java.util.List<mondrian.olap.Hierarchy> restrictedList =
            new java.util.ArrayList<>();
        boolean anyNone = false;
        for (mondrian.olap.Hierarchy h : bridgeDim.getHierarchies()) {
            mondrian.olap.Access a = role.getAccess(h);
            if (a == mondrian.olap.Access.NONE) {
                anyNone = true;
            } else if (a != mondrian.olap.Access.ALL) {
                // CUSTOM (or otherwise partial) — a securing hierarchy.
                restrictedList.add(h);
            }
        }
        if (restrictedList.isEmpty()) {
            if (anyNone) {
                // The bridge dimension is entirely hidden → no fact row
                // qualifies. Fail closed.
                b.universalFalse(true);
            }
            // Otherwise: ALL access everywhere → unsecured, no constraint.
            return;
        }

        // The bridge dimension's member key column (the column the fan-out
        // join reaches through the one-to-many hop — e.g. customer_id).
        RolapAttribute keyAttr = bridgeDim.getKeyAttribute();
        if (keyAttr == null || keyAttr.getKeyList().size() != 1) {
            b.universalFalse(true);
            return;
        }
        RolapSchema.PhysColumn keyCol = keyAttr.getKeyList().get(0);
        if (!(keyCol instanceof RolapSchema.PhysRealColumn)) {
            b.universalFalse(true);
            return;
        }
        RolapStar.Column keyStarCol =
            mg.getRolapStarColumn(bridgeDim, keyCol);
        if (keyStarCol == null) {
            b.universalFalse(true);
            return;
        }

        // Resolve the role-visible member-key values on the lowest level of
        // each securing hierarchy, and the column that they are keys of.
        java.util.List<PlannerRequest.Filter> visibleFilters =
            new java.util.ArrayList<>();
        java.util.List<RolapStar.Table> visibleTables =
            new java.util.ArrayList<>();
        for (mondrian.olap.Hierarchy restricted : restrictedList) {
            java.util.List<Object> visibleKeys =
                visibleBridgeKeyValues(restricted, role, reader);
            RolapStar.Column column =
                lowestLevelKey(mg, bridgeDim, restricted);
            if (visibleKeys == null
                || visibleKeys.isEmpty()
                || column == null)
            {
                // Could not resolve the visible set, or the role can see no
                // bridge members → deny.
                b.universalFalse(true);
                return;
            }
            visibleTables.add(column.getTable());
            visibleFilters.add(
                new PlannerRequest.Filter(
                    new PlannerRequest.Column(
                        column.getTable().getAlias(),
                        ((RolapSchema.PhysRealColumn) column.getExpression())
                            .name),
                    PlannerRequest.Operator.IN,
                    visibleKeys));
        }

        // Ensure the bridge→dimension chain is joined so the key column is in
        // scope (the [All]/no-group case must force the fan-out join). When
        // the load already groups by the bridge dimension this is a no-op.
        RolapStar.Table keyTable = keyStarCol.getTable();
        if (keyTable != factTable
            && !joinedAliases.contains(keyTable.getAlias()))
        {
            ensureJoinedChain(b, factTable, keyTable, joinedAliases);
        }

        // Pin the fan-out grain (the fact-side key of the one-to-many hop) so
        // the symmetric DISTINCT de-dup runs over the visible-owner bridge
        // rows. Only full-count bridges de-dup; a weighted bridge rolls up
        // additively (no DISTINCT), so it must NOT pin the grain — doing so
        // would wrongly collapse a fact's per-owner weighted shares. If a
        // grouping column already pinned it (the bridge is on an axis), leave
        // it; the de-dup target is identical.
        if (!weighted && !b.hasSymmetricGrainColumn()) {
            RolapSchema.PhysColumn grain = bridgeFanoutGrainFor(keyStarCol);
            if (grain instanceof RolapSchema.PhysRealColumn) {
                b.symmetricGrainColumn(
                    new PlannerRequest.Column(
                        grain.relation.getAlias(),
                        ((RolapSchema.PhysRealColumn) grain).name));
            }
        }

        // For a WEIGHTED bridge, forcing the fan-out join into scope (the
        // [All]/no-group case) means the measures were built un-weighted —
        // findBridgeWeightColumn only weights loads that already group by the
        // bridge dimension. Without the weight, the forced fan-out would
        // multiply each fact by its owner count instead of allocating by
        // share. Apply the bridge weight here so the visible-owner fan-out
        // sums SUM(measure × weight). When the load already groups by the
        // bridge dimension the measures are already weighted and this is a
        // no-op (idempotent).
        if (weighted && !b.hasWeightedMeasure()) {
            RolapMeasureGroup.BridgeInfo info = mg.getBridgeInfo(bridgeDim);
            if (info != null
                && info.weightColumn instanceof RolapSchema.PhysRealColumn)
            {
                RolapSchema.PhysRealColumn wc =
                    (RolapSchema.PhysRealColumn) info.weightColumn;
                b.weightMeasures(
                    new PlannerRequest.Column(
                        wc.relation.getAlias(), wc.name));
            } else {
                // Weighted bridge with an unresolvable weight column → cannot
                // safely allocate the forced fan-out. Fail closed.
                b.universalFalse(true);
                return;
            }
        }

        // The IN-list constraint on the bridge dimension key — only bridge
        // rows linking to a visible member contribute to the fan-out.
        for (RolapStar.Table table : visibleTables) {
            if (table != factTable
                && !joinedAliases.contains(table.getAlias()))
            {
                ensureJoinedChain(b, factTable, table, joinedAliases);
            }
        }
        for (PlannerRequest.Filter filter : visibleFilters) {
            b.addFilter(filter);
        }
    }

    /**
     * Returns the column that the members of the lowest level of a hierarchy
     * are keyed by, or null if that is not one real column of the star.
     */
    private static RolapStar.Column lowestLevelKey(
        RolapMeasureGroup mg,
        RolapCubeDimension dimension,
        mondrian.olap.Hierarchy hierarchy)
    {
        java.util.List<? extends mondrian.olap.Level> levels =
            hierarchy.getLevelList();
        if (levels.isEmpty()
            || !(levels.get(levels.size() - 1) instanceof RolapCubeLevel))
        {
            return null;
        }
        RolapAttribute attribute =
            ((RolapCubeLevel) levels.get(levels.size() - 1)).getAttribute();
        if (attribute == null
            || attribute.getKeyList().size() != 1
            || !(attribute.getKeyList().get(0)
                instanceof RolapSchema.PhysRealColumn))
        {
            return null;
        }
        RolapStar.Column column =
            mg.getRolapStarColumn(dimension, attribute.getKeyList().get(0));
        return column != null
            && column.getExpression() instanceof RolapSchema.PhysRealColumn
            ? column
            : null;
    }

    /**
     * #107: the fact-side fan-out grain key reached on the way to
     * {@code keyStarCol} — the fact-side column of the one-to-many bridge
     * link, mirroring {@link #findBridgeFanoutGrain}.
     */
    private static RolapSchema.PhysColumn bridgeFanoutGrainFor(
        RolapStar.Column keyStarCol)
    {
        for (RolapSchema.PhysHop hop : keyStarCol.getTable().getPath().hopList) {
            if (hop.link != null && hop.link.oneToMany) {
                List<RolapSchema.PhysColumn> cl = hop.link.getColumnList();
                if (!cl.isEmpty()) {
                    return cl.get(0);
                }
            }
        }
        return null;
    }

    /**
     * #107 Vector 2b: the role-visible member-key values on the bridge
     * dimension's bottom (key) level. Enumerates the level's members through
     * the role-scoped {@link SchemaReader} and keeps those the role can access
     * ({@code getAccess != NONE}). Returns {@code null} if the level/members
     * cannot be resolved (caller fails closed).
     */
    private static java.util.List<Object> visibleBridgeKeyValues(
        mondrian.olap.Hierarchy hier,
        mondrian.olap.Role role,
        mondrian.olap.SchemaReader reader)
    {
        if (hier == null) {
            return null;
        }
        mondrian.olap.Level[] levels = hier.getLevels();
        if (levels == null || levels.length == 0) {
            return null;
        }
        // The key level is the deepest level (the member-key grain). A bridge
        // dimension's key attribute drives the fan-out join key.
        mondrian.olap.Level keyLevel = levels[levels.length - 1];
        java.util.List<mondrian.olap.Member> members;
        try {
            members = reader.getLevelMembers(keyLevel, false);
        } catch (RuntimeException ex) {
            return null;
        }
        if (members == null) {
            return null;
        }
        java.util.List<Object> keys = new java.util.ArrayList<>();
        for (mondrian.olap.Member m : members) {
            if (m.isAll() || m.isCalculated()) {
                continue;
            }
            if (role.getAccess(m) == mondrian.olap.Access.NONE) {
                continue;
            }
            if (!(m instanceof mondrian.rolap.RolapMember)) {
                // Cannot extract a stable key → deny (fail closed).
                return null;
            }
            Object key = ((mondrian.rolap.RolapMember) m).getKey();
            keys.add(key);
        }
        return keys;
    }

    /**
     * Stitch every join edge from {@code factTable} to {@code leaf} into
     * the request, in fact→leaf order, skipping edges already emitted.
     *
     * <p>Walks {@link RolapStar.Table#getParentTable()} from {@code leaf}
     * up to {@code factTable}, then replays the chain downward so the
     * renderer sees fact first, then each intermediate dim in attachment
     * order. Each edge is translated from the {@link RolapSchema.PhysLink}
     * on that intermediate table's last {@link RolapSchema.PhysHop}.
     *
     * <p>For the first-hop edge (child of fact), the emitted Join keeps
     * {@code leftTable == null} — back-compat with single-hop callers and
     * with the renderer's fact-rooted {@code b.field(2, 0, ...)} lookup.
     * For every subsequent edge, {@code leftTable} is set to the parent
     * table's alias so the renderer can disambiguate columns that share
     * names across the chain (e.g. {@code product_class_id}).
     */
    /**
     * #107: resolve the weighted-bridge allocation column for a segment
     * load, or {@code null} if this load does not group by a weighted
     * bridge dimension.
     *
     * <p>The fan-out marker ({@code oneToMany}) lives on the shared
     * physical star, so any load that groups by a bridge dimension can
     * spot the fan-out hop. But the <em>weight</em> is a property of the
     * {@code <BridgeLink>} on a specific measure group, and two cubes can
     * share one star (keyed by fact table) — one declaring the bridge
     * full-count, the other weighted. So we identify the bridge relation
     * from the fan-out hop, then disambiguate the allocation by the owning
     * cube (read from the segment's measure) rather than trusting the
     * shared star path.
     */
    private static RolapSchema.PhysColumn findBridgeWeightColumn(
        RolapStar.Column[] columns,
        List<Segment> segments,
        RolapStar star)
    {
        // 1) Find the bridge (fan-out) relation among the grouping columns.
        RolapSchema.PhysRelation bridgeRel = null;
        for (RolapStar.Column col : columns) {
            for (RolapSchema.PhysHop hop : col.getTable().getPath().hopList) {
                if (hop.link != null && hop.link.oneToMany) {
                    bridgeRel = hop.relation;
                    break;
                }
            }
            if (bridgeRel != null) {
                break;
            }
        }
        if (bridgeRel == null) {
            return null;
        }
        // 2) Resolve the owning cube and consult its measure groups' bridge
        //    allocation. A weighted bridge to this relation contributes its
        //    weight column; a full-count bridge (or another cube's load)
        //    leaves the measures un-weighted.
        String cubeName = null;
        for (Segment s : segments) {
            if (s.aggMeasure != null) {
                cubeName = s.aggMeasure.getCubeName();
                if (cubeName != null) {
                    break;
                }
            }
        }
        if (cubeName == null) {
            return null;
        }
        mondrian.olap.Cube cube = star.getSchema().lookupCube(cubeName, false);
        if (!(cube instanceof RolapCube)) {
            return null;
        }
        for (RolapMeasureGroup mg : ((RolapCube) cube).getMeasureGroups()) {
            for (RolapMeasureGroup.BridgeInfo info : mg.getBridgeInfos()) {
                if (info.weighted
                    && info.weightColumn != null
                    && info.weightColumn.relation == bridgeRel)
                {
                    return info.weightColumn;
                }
            }
        }
        return null;
    }

    /**
     * #103: when a grouping column is reached through a fan-out hop, return
     * the fact-grain key column that the {@link PlannerRequest} must
     * de-duplicate on (the fact-side column of the one-to-many link), or
     * {@code null} if this load does not fan out. Used for the full-count
     * symmetric aggregate; the weighted path uses
     * {@link #findBridgeWeightColumn} instead.
     */
    private static RolapSchema.PhysColumn findBridgeFanoutGrain(
        RolapStar.Column[] columns)
    {
        for (RolapStar.Column col : columns) {
            for (RolapSchema.PhysHop hop : col.getTable().getPath().hopList) {
                if (hop.link != null && hop.link.oneToMany) {
                    List<RolapSchema.PhysColumn> cl =
                        hop.link.getColumnList();
                    if (!cl.isEmpty()) {
                        return cl.get(0);
                    }
                }
            }
        }
        return null;
    }

    /**
     * #119 measure-level distinct grain: if every segment in this load is a
     * measure that declares the SAME {@code distinctKeyColumn}, pin
     * {@link PlannerRequest.Builder#symmetricGrainColumn} from that key so
     * {@code emitSymmetricAggregate} de-duplicates the operand on the key
     * before aggregating — the bridge-free counterpart of {@link
     * #findBridgeFanoutGrain}.
     *
     * <p>Fails closed: a load mixing a distinct-grain measure with a plain
     * measure (de-duping a plain SUM would be silently wrong) or mixing two
     * different distinct keys (the request-wide grain cannot satisfy both) is
     * refused with {@link UnsupportedTranslation}, so the caller re-issues it
     * as homogeneous per-measure segments. A bridge grain already pinned by
     * the #103 path takes precedence and is left untouched (a bridge load
     * never carries a measure-level distinct key in the corpus, but the guard
     * keeps the two grains from clobbering each other).
     */
    private static void applyMeasureLevelDistinctGrain(
        PlannerRequest.Builder b,
        List<Segment> segments)
    {
        RolapSchema.PhysColumn distinctKey = null;
        boolean anyDistinct = false;
        boolean anyPlain = false;
        for (Segment seg : segments) {
            RolapSchema.PhysColumn k = seg.aggMeasure.getDistinctKeyColumn();
            if (k == null) {
                anyPlain = true;
                continue;
            }
            anyDistinct = true;
            if (distinctKey == null) {
                distinctKey = k;
            } else if (!distinctKey.equals(k)) {
                throw new UnsupportedTranslation(
                    "fromSegmentLoad: measures with different distinctKeyColumn "
                    + "in one load (" + distinctKey + " vs " + k + ")");
            }
        }
        if (!anyDistinct) {
            return;
        }
        if (anyPlain) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: a distinct-grain measure cannot share a load "
                + "with a plain measure (the request-wide DISTINCT would "
                + "mis-aggregate the plain one)");
        }
        if (b.hasSymmetricGrainColumn()) {
            // A bridge fan-out grain is already pinned; do not clobber it.
            return;
        }
        if (!(distinctKey instanceof RolapSchema.PhysRealColumn)) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: distinctKeyColumn is not a real column: "
                + distinctKey);
        }
        b.symmetricGrainColumn(
            new PlannerRequest.Column(
                distinctKey.relation.getAlias(),
                ((RolapSchema.PhysRealColumn) distinctKey).name));
    }

    private static void ensureJoinedChain(
        PlannerRequest.Builder b,
        RolapStar.Table factTable,
        RolapStar.Table leaf,
        java.util.Set<String> joinedAliases)
    {
        // Collect fact → leaf chain (excluding fact itself).
        java.util.Deque<RolapStar.Table> chain = new java.util.ArrayDeque<>();
        for (RolapStar.Table t = leaf; t != null && t != factTable;
             t = t.getParentTable())
        {
            chain.push(t);
        }
        if (chain.isEmpty()) {
            return;
        }
        // Sanity: the top of the chain's parent must be the fact (the
        // walk terminated on `t == factTable`). If it didn't, we never
        // reached the fact — bail.
        RolapStar.Table top = chain.peek();
        if (top.getParentTable() != factTable) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: dim table " + leaf.getAlias()
                + " does not descend from fact "
                + factTable.getAlias());
        }

        RolapStar.Table prev = factTable;
        while (!chain.isEmpty()) {
            RolapStar.Table next = chain.pop();
            String nextAlias = next.getAlias();
            if (!joinedAliases.add(nextAlias)) {
                prev = next;
                continue;
            }
            addChainEdge(b, prev, next);
            prev = next;
        }
    }

    /**
     * Emit a single chain edge: join {@code parent}'s row on LHS to
     * {@code child}'s row on RHS. The {@link RolapSchema.PhysLink} is
     * read from {@code child.getPath()}'s last hop, where
     * {@code link.targetRelation} is the FK-bearing relation (the RHS
     * from the link's perspective) and {@code link.sourceKey.relation}
     * is the PK-bearing relation.
     *
     * <p>In a classic star schema the parent is fact and the FK lives on
     * fact; in a snowflake mid-chain the parent is itself a dim that
     * bears the FK to the child dim. Either way, FK-side = link target,
     * PK-side = link source — nothing in the link itself changes.
     */
    private static void addChainEdge(
        PlannerRequest.Builder b,
        RolapStar.Table parent,
        RolapStar.Table child)
    {
        RolapSchema.PhysPath path = child.getPath();
        if (path.hopList.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: empty PhysPath on "
                + child.getAlias());
        }
        RolapSchema.PhysHop lastHop =
            path.hopList.get(path.hopList.size() - 1);
        RolapSchema.PhysLink link = lastHop.link;
        if (link == null) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: null link on dim hop for "
                + child.getAlias());
        }
        List<RolapSchema.PhysColumn> fkCols = link.getColumnList();
        if (fkCols.size() != 1) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: composite join keys not supported "
                + "(edge " + parent.getAlias() + "→" + child.getAlias()
                + ", arity=" + fkCols.size() + ")");
        }
        RolapSchema.PhysColumn fkCol = fkCols.get(0);
        if (!(fkCol instanceof RolapSchema.PhysRealColumn)) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: non-real FK column on edge "
                + parent.getAlias() + "→" + child.getAlias());
        }
        RolapSchema.PhysKey srcKey = link.getSourceKey();
        List<RolapSchema.PhysColumn> pkCols = srcKey.getColumnList();
        if (pkCols.size() != 1) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: composite PK keys not supported "
                + "(edge " + parent.getAlias() + "→" + child.getAlias()
                + ")");
        }
        RolapSchema.PhysColumn pkCol = pkCols.get(0);
        if (!(pkCol instanceof RolapSchema.PhysRealColumn)) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: non-real PK column on edge "
                + parent.getAlias() + "→" + child.getAlias());
        }
        // Figure out which side of the link is parent vs child. The FK
        // column lives on link.targetRelation; the PK column on
        // link.sourceKey.relation. Either could be parent or child
        // depending on hop direction.
        RolapSchema.PhysRelation parentRel = parent.getRelation();
        RolapSchema.PhysRelation childRel = child.getRelation();
        String fkColName = ((RolapSchema.PhysRealColumn) fkCol).name;
        String pkColName = ((RolapSchema.PhysRealColumn) pkCol).name;
        String leftKey;
        String rightKey;
        if (link.targetRelation == parentRel
            && srcKey.getRelation() == childRel)
        {
            // Parent holds the FK (e.g. fact→product: fact.product_id
            // points at product.product_id PK).
            leftKey = fkColName;
            rightKey = pkColName;
        } else if (link.targetRelation == childRel
            && srcKey.getRelation() == parentRel)
        {
            // Parent holds the PK; child holds the FK. In FoodMart this
            // is rare at the fact→dim edge but plausible mid-chain if the
            // schema is declared with the "reverse" link orientation.
            leftKey = pkColName;
            rightKey = fkColName;
        } else {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: PhysLink endpoints do not match the "
                + "parent/child RolapStar.Table pair "
                + "(edge " + parent.getAlias() + "→" + child.getAlias()
                + "; link "
                + (link.targetRelation == null
                    ? "null"
                    : link.targetRelation.getAlias())
                + "→"
                + (srcKey.getRelation() == null
                    ? "null"
                    : srcKey.getRelation().getAlias())
                + ")");
        }
        // Fact-rooted edge: keep leftTable null for back-compat with
        // single-hop callers and the renderer's b.field(2,0,...) path.
        // Snowflake mid-chain edge: set leftTable to the parent alias.
        String leftTableAlias =
            parent.getParentTable() == null ? null : parent.getAlias();
        // Issue #46 third-class fix: when the child's alias differs from
        // its physical table name (e.g. multiple DimensionUsages of the
        // same shared dim → store / store_1 / store_2), pass the
        // physical name so CalciteSqlPlanner.build can scan(physName)
        // .as(alias) instead of trying to look up the alias as a real
        // table in JdbcSchema.
        String childPhysName =
            childRel instanceof RolapSchema.PhysTable
                ? ((RolapSchema.PhysTable) childRel).getName()
                : null;
        String childAlias = child.getAlias();
        b.addJoin(
            new PlannerRequest.Join(
                childAlias,
                leftKey,
                rightKey,
                PlannerRequest.JoinKind.INNER,
                leftTableAlias,
                (childPhysName == null
                    || childPhysName.equals(childAlias))
                    ? null : childPhysName));
    }

    /**
     * Translates a per-grouping-column {@link StarColumnPredicate} into one
     * or more filters on the given column and appends them to the builder.
     *
     * <p>Returns {@code true} when the predicate reduces to FALSE (no rows
     * can match) — the caller should flip {@code universalFalse}.
     *
     * <p>Supported shapes:
     * <ul>
     *   <li>{@link ValueColumnPredicate} → single EQ filter.</li>
     *   <li>{@link LiteralColumnPredicate} TRUE → no filter contribution.
     *       FALSE → universalFalse.</li>
     *   <li>{@link ListColumnPredicate} with N value children → IN-style
     *       filter (OR-of-equalities at render time). Single-value list
     *       collapses to EQ. Empty list → universalFalse.</li>
     * </ul>
     */
    static boolean addColumnPredicateFilters(
        PlannerRequest.Builder b,
        PlannerRequest.Column col,
        StarColumnPredicate p)
    {
        if (p instanceof ValueColumnPredicate) {
            b.addFilter(
                new PlannerRequest.Filter(
                    col,
                    unwrapSqlNull(((ValueColumnPredicate) p).getValue())));
            return false;
        }
        if (p instanceof LiteralColumnPredicate) {
            boolean v = ((LiteralColumnPredicate) p).getValue();
            return !v; // TRUE → no filter; FALSE → universalFalse
        }
        if (p instanceof ListColumnPredicate) {
            ListColumnPredicate lp = (ListColumnPredicate) p;
            List<StarColumnPredicate> kids = lp.getPredicates();
            if (kids.isEmpty()) {
                return true; // empty OR = never matches
            }
            List<Object> literals = new java.util.ArrayList<>(kids.size());
            for (StarColumnPredicate kid : kids) {
                if (!(kid instanceof ValueColumnPredicate)) {
                    throw new UnsupportedTranslation(
                        "fromSegmentLoad: ListColumnPredicate child is not "
                        + "a ValueColumnPredicate: "
                        + kid.getClass().getName());
                }
                literals.add(
                    unwrapSqlNull(((ValueColumnPredicate) kid).getValue()));
            }
            if (literals.size() == 1) {
                b.addFilter(new PlannerRequest.Filter(col, literals.get(0)));
            } else {
                b.addFilter(
                    new PlannerRequest.Filter(
                        col, PlannerRequest.Operator.IN, literals));
            }
            return false;
        }
        if (p instanceof MinusStarPredicate) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: MinusStarPredicate not yet supported");
        }
        throw new UnsupportedTranslation(
            "fromSegmentLoad: unsupported column predicate "
            + p.getClass().getName());
    }

    /**
     * Translates a compound {@link StarPredicate} (AndPredicate /
     * OrPredicate / bare column predicate) and appends filter
     * contributions to the builder. Returns {@code true} when the
     * predicate reduces to FALSE.
     *
     * <p>An {@link AndPredicate} with N children contributes a conjunction:
     * each child is translated independently and the resulting filters are
     * AND-ed together (which is what successive {@code b.filter(...)} calls
     * already do on the Calcite side).
     *
     * <p>{@link OrPredicate} across columns is rejected — single-column OR
     * is already modelled by {@link ListColumnPredicate}, and true
     * cross-column disjunction would require a different filter shape on
     * {@link PlannerRequest}.
     */
    static boolean addCompoundFilters(
        PlannerRequest.Builder b, StarPredicate sp)
    {
        if (sp instanceof StarColumnPredicate) {
            StarColumnPredicate cp = (StarColumnPredicate) sp;
            PredicateColumn pc = cp.getColumn();
            PlannerRequest.Column col = columnForPredicate(pc);
            return addColumnPredicateFilters(b, col, cp);
        }
        if (sp instanceof AndPredicate) {
            boolean anyFalse = false;
            for (StarPredicate child : ((AndPredicate) sp).getChildren()) {
                anyFalse |= addCompoundFilters(b, child);
            }
            return anyFalse;
        }
        if (sp instanceof OrPredicate) {
            return addOrPredicateFilter(b, (OrPredicate) sp);
        }
        if (sp instanceof MinusStarPredicate) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: MinusStarPredicate not yet supported");
        }
        throw new UnsupportedTranslation(
            "fromSegmentLoad: unsupported compound predicate "
            + sp.getClass().getName());
    }

    /**
     * Translate an {@link OrPredicate} into one filter contribution.
     *
     * <p>Three supported child shapes:
     * <ul>
     *   <li>All children {@link ValueColumnPredicate} / single-leaf
     *       {@link AndPredicate} over the <em>same</em> column →
     *       collapse to IN-list (EQ when only one value).</li>
     *   <li>All children {@link AndPredicate} over the same multi-column
     *       column set → emit a {@link PlannerRequest.TupleFilter} with
     *       one row per AND.</li>
     *   <li>Mixed Value + single-leaf AND on the same column → promote
     *       Values to single-leaf ANDs and collapse to IN-list.</li>
     * </ul>
     * Returns {@code true} on universalFalse (empty OR).
     */
    private static boolean addOrPredicateFilter(
        PlannerRequest.Builder b, OrPredicate or)
    {
        List<StarPredicate> children = or.getChildren();
        if (children.isEmpty()) {
            return true;
        }
        List<PredicateColumn> cols = or.getColumnList();

        // Single-column: collapse to IN-list regardless of whether each
        // child is a ValueColumnPredicate or an AndPredicate-with-one-leaf.
        if (cols.size() == 1) {
            PredicateColumn pc = cols.get(0);
            List<Object> literals = new java.util.ArrayList<>();
            for (StarPredicate child : children) {
                Object v = singleColumnValue(child, pc);
                if (v == UNPROMOTABLE) {
                    throw new UnsupportedTranslation(
                        "fromSegmentLoad: OrPredicate single-column child "
                        + "shape not supported: "
                        + child.getClass().getName());
                }
                literals.add(v);
            }
            PlannerRequest.Column col = columnForPredicate(pc);
            if (literals.size() == 1) {
                b.addFilter(new PlannerRequest.Filter(col, literals.get(0)));
            } else {
                b.addFilter(
                    new PlannerRequest.Filter(
                        col, PlannerRequest.Operator.IN, literals));
            }
            return false;
        }

        // Multi-column: every child must be an AndPredicate whose leaves
        // are ValueColumnPredicates covering the same column set.
        List<PredicateColumn> orderedCols =
            new java.util.ArrayList<>(cols);
        List<List<Object>> rows = new java.util.ArrayList<>(children.size());
        for (StarPredicate child : children) {
            if (!(child instanceof AndPredicate)) {
                throw new UnsupportedTranslation(
                    "fromSegmentLoad: OrPredicate multi-column child is "
                    + "not an AndPredicate: "
                    + child.getClass().getName());
            }
            AndPredicate and = (AndPredicate) child;
            java.util.Map<RolapSchema.PhysColumn, Object> byCol =
                new java.util.HashMap<>();
            for (StarPredicate leaf : and.getChildren()) {
                if (!(leaf instanceof ValueColumnPredicate)) {
                    throw new UnsupportedTranslation(
                        "fromSegmentLoad: OrPredicate AND leaf is not a "
                        + "ValueColumnPredicate: "
                        + leaf.getClass().getName());
                }
                ValueColumnPredicate v = (ValueColumnPredicate) leaf;
                byCol.put(
                    v.getColumn().physColumn, unwrapSqlNull(v.getValue()));
            }
            // Mondrian's OrPredicate may have children that cover only
            // a subset of the OR's columns — the missing columns are
            // effectively unconstrained ("any value") for that
            // alternative. Use the WILDCARD sentinel so the TupleFilter
            // renderer can skip the column in this row's predicate.
            List<Object> row = new java.util.ArrayList<>(orderedCols.size());
            for (PredicateColumn pc : orderedCols) {
                if (byCol.containsKey(pc.physColumn)) {
                    row.add(byCol.get(pc.physColumn));
                } else {
                    row.add(WILDCARD_VALUE);
                }
            }
            rows.add(row);
        }
        List<PlannerRequest.Column> outCols =
            new java.util.ArrayList<>(orderedCols.size());
        for (PredicateColumn pc : orderedCols) {
            outCols.add(columnForPredicate(pc));
        }
        b.addTupleFilter(new PlannerRequest.TupleFilter(outCols, rows));
        return false;
    }

    /** Sentinel: child is not a promotable single-column equality. */
    private static final Object UNPROMOTABLE = new Object();

    /**
     * If {@code child} is a single-column equality on {@code pc} (either a
     * {@link ValueColumnPredicate} or an {@link AndPredicate} with exactly
     * one {@link ValueColumnPredicate} leaf on the same column), returns
     * the literal value. Otherwise returns {@link #UNPROMOTABLE}.
     */
    private static Object singleColumnValue(
        StarPredicate child, PredicateColumn pc)
    {
        if (child instanceof ValueColumnPredicate) {
            ValueColumnPredicate v = (ValueColumnPredicate) child;
            if (v.getColumn().physColumn != pc.physColumn) {
                return UNPROMOTABLE;
            }
            return unwrapSqlNull(v.getValue());
        }
        if (child instanceof AndPredicate) {
            AndPredicate and = (AndPredicate) child;
            if (and.getChildren().size() != 1) {
                return UNPROMOTABLE;
            }
            StarPredicate leaf = and.getChildren().get(0);
            if (!(leaf instanceof ValueColumnPredicate)) {
                return UNPROMOTABLE;
            }
            ValueColumnPredicate v = (ValueColumnPredicate) leaf;
            if (v.getColumn().physColumn != pc.physColumn) {
                return UNPROMOTABLE;
            }
            return unwrapSqlNull(v.getValue());
        }
        return UNPROMOTABLE;
    }

    private static PlannerRequest.Column columnForPredicate(PredicateColumn pc)
    {
        RolapSchema.PhysColumn phys = pc.physColumn;
        if (!(phys instanceof RolapSchema.PhysRealColumn)) {
            throw new UnsupportedTranslation(
                "fromSegmentLoad: compound predicate on non-real column "
                + phys);
        }
        String alias = phys.relation == null ? null : phys.relation.getAlias();
        return new PlannerRequest.Column(
            alias, ((RolapSchema.PhysRealColumn) phys).name);
    }

    /**
     * Collects the set of {@link RolapStar.Table} instances referenced by
     * the columns in a compound-predicate list. Used to ensure joins are
     * added for any dim table the compound predicates filter on.
     */
    private static java.util.Set<RolapStar.Table> collectCompoundTables(
        List<StarPredicate> predicates, RolapStar star)
    {
        java.util.Set<RolapStar.Table> out = new java.util.LinkedHashSet<>();
        for (StarPredicate sp : predicates) {
            for (PredicateColumn pc : sp.getColumnList()) {
                RolapStar.Table t = findStarTable(
                    star.getFactTable(), pc.physColumn.relation);
                if (t == null) {
                    throw new UnsupportedTranslation(
                        "fromSegmentLoad: compound predicate references "
                        + "column on unknown relation "
                        + pc.physColumn.relation);
                }
                out.add(t);
            }
        }
        return out;
    }

    private static RolapStar.Table findStarTable(
        RolapStar.Table root, RolapSchema.PhysRelation rel)
    {
        if (root.getRelation() == rel) {
            return root;
        }
        for (RolapStar.Table child : root.getChildren()) {
            RolapStar.Table hit = findStarTable(child, rel);
            if (hit != null) {
                return hit;
            }
        }
        return null;
    }

    private static String realTableName(RolapStar.Table t) {
        RolapSchema.PhysRelation rel = t.getRelation();
        if (rel instanceof RolapSchema.PhysTable) {
            return ((RolapSchema.PhysTable) rel).getName();
        }
        return null;
    }

    /**
     * Whether {@link CalciteSqlPlanner} can scan {@code rel}.
     *
     * <p>A {@code PhysTable} is scanned by its database table name. An
     * {@code <InlineTable>} or {@code <View>} does not exist in the database,
     * so {@link mondrian.calcite.VirtualRelation} registers it in the Calcite
     * schema under its Mondrian alias and it is scanned by that -- which is
     * what {@link #realTableName} returning null already asks the renderer to
     * do. There is no third kind of relation; naming them explicitly means a
     * future one is declined rather than silently scanned as a table that is
     * not there.
     *
     * @param rel Physical relation, may be null
     * @return whether the relation can be scanned
     */
    private static boolean isScannable(RolapSchema.PhysRelation rel) {
        return rel instanceof RolapSchema.PhysTable
            || rel instanceof RolapSchema.PhysInlineTable
            || rel instanceof RolapSchema.PhysView;
    }

    /**
     * The name {@link CalciteSqlPlanner} scans {@code rel} by: the database
     * table name for a {@code PhysTable}, the Mondrian alias for a relation
     * that exists only in the schema. See {@link #isScannable}.
     *
     * @param rel Physical relation
     * @return name to scan
     */
    private static String scanName(RolapSchema.PhysRelation rel) {
        return rel instanceof RolapSchema.PhysTable
            ? ((RolapSchema.PhysTable) rel).getName()
            : rel.getAlias();
    }

    /** Pair: translated {@link PlannerRequest.AggFn} + DISTINCT flag. */
    static final class AggOp {
        final PlannerRequest.AggFn fn;
        final boolean distinct;
        /** #104: fraction (0..1) for PERCENTILE_CONT; null otherwise. */
        final Double percentileFraction;
        AggOp(PlannerRequest.AggFn fn, boolean distinct) {
            this(fn, distinct, null);
        }
        AggOp(
            PlannerRequest.AggFn fn, boolean distinct,
            Double percentileFraction)
        {
            this.fn = fn;
            this.distinct = distinct;
            this.percentileFraction = percentileFraction;
        }
    }

    static AggOp mapAggregator(RolapAggregator agg) {
        if (agg == RolapAggregator.Sum) {
            return new AggOp(PlannerRequest.AggFn.SUM, false);
        }
        if (agg == RolapAggregator.Count) {
            return new AggOp(PlannerRequest.AggFn.COUNT, false);
        }
        if (agg == RolapAggregator.Min) {
            return new AggOp(PlannerRequest.AggFn.MIN, false);
        }
        if (agg == RolapAggregator.Max) {
            return new AggOp(PlannerRequest.AggFn.MAX, false);
        }
        if (agg == RolapAggregator.Avg) {
            return new AggOp(PlannerRequest.AggFn.AVG, false);
        }
        if (agg == RolapAggregator.DistinctCount) {
            return new AggOp(PlannerRequest.AggFn.COUNT, true);
        }
        // #104 non-additive leaf aggregators → PERCENTILE_CONT(fraction).
        if (agg instanceof RolapAggregator.PercentileAggregator) {
            return new AggOp(
                PlannerRequest.AggFn.PERCENTILE_CONT, false,
                ((RolapAggregator.PercentileAggregator) agg).fraction);
        }
        throw new UnsupportedTranslation(
            "fromSegmentLoad: unsupported aggregator "
            + (agg == null ? "null" : agg.getName()));
    }

    /**
     * Translate a single-column cardinality probe
     * (<code>select count(distinct "col") from "schema"."table"</code>)
     * into a {@link PlannerRequest}.
     *
     * <p>Third dispatch seam (Task C) — mirrors segment-load / tuple-read
     * wiring. The probe shape is trivially translatable: one measure
     * (COUNT DISTINCT), zero group-by, no filter, no join. We only reject
     * shapes that would confuse the Calcite schema lookup — namely a
     * non-empty DB-schema qualifier that doesn't match the one the
     * per-DataSource {@link CalciteMondrianSchema} was built against.
     *
     * @param schema table's DB schema, or null for unqualified/default
     * @param table table name (required)
     * @param column column whose cardinality is being probed (required)
     * @throws UnsupportedTranslation if the shape cannot be translated
     */
    public static PlannerRequest fromCardinalityProbe(
        String schema, String table, String column)
    {
        try {
            return translateCardinalityProbe(schema, table, column);
        } catch (UnsupportedTranslation ex) {
            CARDINALITY_PROBE_UNSUPPORTED_COUNT.incrementAndGet();
            UNSUPPORTED_COUNT.incrementAndGet();
            throw ex;
        }
    }

    private static PlannerRequest translateCardinalityProbe(
        String schema, String table, String column)
    {
        if (table == null || table.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromCardinalityProbe: null/empty table");
        }
        if (column == null || column.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromCardinalityProbe: null/empty column");
        }
        // Worktree-#1 schemas are unqualified (or resolved by the per-
        // DataSource JdbcSchema reflection in CalciteMondrianSchema). If a
        // non-empty DB-schema qualifier ever appears, bail — the legacy
        // string handles it correctly, and probing the right resolution
        // story for multi-schema setups belongs in a later worktree.
        if (schema != null && !schema.isEmpty()) {
            throw new UnsupportedTranslation(
                "fromCardinalityProbe: qualified schema '" + schema
                + "' not yet supported");
        }
        PlannerRequest.Builder b = PlannerRequest.builder(table);
        b.addMeasure(
            new PlannerRequest.Measure(
                PlannerRequest.AggFn.COUNT,
                new PlannerRequest.Column(null, column),
                "c",
                true));
        return b.build();
    }

    /** Count of shapes rejected on cardinality-probe dispatch
     *  (fromCardinalityProbe) — pure observability, not a fallback signal. */
    public static long cardinalityProbeUnsupportedCount() {
        return CARDINALITY_PROBE_UNSUPPORTED_COUNT.get();
    }

    /** Count of shapes rejected on segment-load dispatch (fromSegmentLoad)
     *  — pure observability, not a fallback signal. */
    public static long segmentLoadUnsupportedCount() {
        return SEGMENT_LOAD_UNSUPPORTED_COUNT.get();
    }

    /** Count of shapes rejected on tuple-read dispatch (fromTupleRead)
     *  — pure observability, not a fallback signal. */
    public static long tupleReadUnsupportedCount() {
        return TUPLE_READ_UNSUPPORTED_COUNT.get();
    }

    /** Total number of shapes rejected by the translator across every
     *  dispatch site in this run. Under backend=calcite each increment
     *  corresponds to an UnsupportedTranslation that propagated to the
     *  caller (no fallback). */
    public static long unsupportedCount() {
        return UNSUPPORTED_COUNT.get();
    }

    /** Calc-pushdown counter: incremented when an arithmetic calc was
     *  successfully classified as pushable by the translator path
     *  (Task T). */
    public static long calcPushedCount() {
        return CalcPushdownRegistry.pushedCount();
    }

    /** Calc-pushdown counter: incremented when an arithmetic calc was
     *  rejected as non-pushable by {@link ArithmeticCalcAnalyzer}
     *  (Task T). */
    public static long calcRejectedCount() {
        return CalcPushdownRegistry.rejectedCount();
    }

    /** Reset calc-pushdown counters (test-only). */
    public static void resetCalcPushdownCounters() {
        CalcPushdownRegistry.resetCounters();
    }

    /**
     * Classify the currently-registered calcs (via
     * {@link CalcPushdownRegistry#activate}) and tick the pushed/
     * rejected counters. Pure observability; no side-effect on segment-
     * load SQL. Returns the number of calcs that classified as pushable.
     *
     * <p>Task T uses this from the pushdown-assertion harness mode.
     * A future extension can plumb the pushable set through
     * {@link PlannerRequest.ComputedMeasure} into an actual segment-load
     * translation; today we leave the evaluator path unchanged to keep
     * cell-set parity and avoid an invasive RolapEvaluator refactor.
     */
    public static int classifyAndRecordActiveCalcs() {
        int pushed = 0;
        for (CalcPushdownRegistry.Entry e
            : CalcPushdownRegistry.active())
        {
            ArithmeticCalcAnalyzer.Classification cls =
                ArithmeticCalcAnalyzer.classify(
                    (mondrian.olap.Exp) e.expression,
                    java.util.Collections.<Member>emptySet());
            if (cls.isPushable()) {
                CalcPushdownRegistry.onPushed();
                pushed++;
            } else {
                CalcPushdownRegistry.onRejected();
            }
        }
        return pushed;
    }

    /**
     * Task T.1 runtime hook: at MDX query start, walk the query's calc
     * members, classify each via {@link ArithmeticCalcAnalyzer}, and
     * register the pushable ones with {@link CalcPushdownRegistry} so
     * {@link #fromSegmentLoad} can add them as {@link
     * PlannerRequest.ComputedMeasure} entries on subsequent segment
     * loads. No-op when the backend is not Calcite.
     *
     * <p>Clears any prior registry state before populating. Counters are
     * ticked (pushed / rejected) as a side-effect so observability is
     * accurate even for queries that never touch a segment load.
     *
     * <p>The caller (today: {@link mondrian.rolap.RolapResult}) is
     * responsible for calling {@link CalcPushdownRegistry#clear()} in a
     * finally block so state does not leak across queries on the same
     * thread.
     */
    public static void registerCalcsFromQuery(
        mondrian.olap.Query query,
        Object execution)
    {
        CalcPushdownRegistry.clear();
        CalcPushdownRegistry.clearExecution(execution);
        if (query == null) {
            return;
        }
        if (!MondrianBackend.isCurrentCalcite()) {
            return;
        }
        mondrian.olap.Formula[] formulas = query.getFormulas();
        if (formulas == null || formulas.length == 0) {
            return;
        }
        java.util.List<CalcPushdownRegistry.Entry> entries =
            new java.util.ArrayList<>();
        for (mondrian.olap.Formula f : formulas) {
            if (f == null || !f.isMember()) {
                continue;
            }
            Member m = f.getMdxMember();
            if (m == null || !m.isMeasure() || !m.isCalculated()) {
                continue;
            }
            mondrian.olap.Exp exp = f.getExpression();
            if (exp == null) {
                continue;
            }
            ArithmeticCalcAnalyzer.Classification cls =
                ArithmeticCalcAnalyzer.classify(
                    exp, java.util.Collections.<Member>emptySet());
            if (cls.isPushable()) {
                CalcPushdownRegistry.onPushed();
                entries.add(
                    new CalcPushdownRegistry.Entry(m, exp, cls));
            } else {
                CalcPushdownRegistry.onRejected();
            }
        }
        if (!entries.isEmpty()) {
            // Register both the thread-local (so unit tests that poke
            // the registry directly still see entries on the calling
            // thread) and the Execution-keyed map (so cross-thread
            // segment-load translation can reach the entries via
            // Locus.peek().execution on a worker).
            CalcPushdownRegistry.activate(entries);
            if (execution != null) {
                CalcPushdownRegistry.activateForExecution(
                    execution, entries);
            }
        }
    }

    /** Overload for callers without an {@link mondrian.server.Execution}
     *  handle — populates only the thread-local side of the registry. */
    public static void registerCalcsFromQuery(
        mondrian.olap.Query query)
    {
        registerCalcsFromQuery(query, null);
    }

    /** Reset the unsupported counters (test-only). */
    public static void resetUnsupportedCount() {
        UNSUPPORTED_COUNT.set(0L);
        SEGMENT_LOAD_UNSUPPORTED_COUNT.set(0L);
        TUPLE_READ_UNSUPPORTED_COUNT.set(0L);
        CARDINALITY_PROBE_UNSUPPORTED_COUNT.set(0L);
    }
}

// End CalcitePlannerAdapters.java
