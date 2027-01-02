/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2027 Spicule LTD
* All Rights Reserved.
*/
package mondrian.rolap;

import mondrian.calcite.QueryParameterContext;
import mondrian.olap.Access;
import mondrian.olap.DelegatingRole;
import mondrian.olap.Hierarchy;
import mondrian.olap.Level;
import mondrian.olap.Member;
import mondrian.olap.OlapElement;
import mondrian.olap.Role;
import mondrian.olap.RoleImpl;
import mondrian.rolap.sql.SqlQuery;
import mondrian.server.Locus;

import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Role of a connection that has predicate grants
 * ({@code <PredicateGrant>}).
 *
 * <p>A predicate grant limits the rows of a fact table. If the members of a
 * level are read from that same table, the grant limits the members too: this
 * role sees a member only if the table has a row for it that the grant allows.
 * Members read from any other table are not affected.</p>
 */
class PredicateSecuredRole extends DelegatingRole {
    /** How long a list of visible members is used. */
    private static final long MAX_AGE_NANOS = 60L * 1000 * 1000 * 1000;

    private final RolapConnection connection;

    private final Map<RolapCubeLevel, VisibleKeys> visibleKeys =
        new HashMap<RolapCubeLevel, VisibleKeys>();

    private PredicateSecuredRole(Role role, RolapConnection connection) {
        super(role);
        this.connection = connection;
    }

    /** Returns a role that applies the predicate grants of {@code role}. */
    static Role of(Role role, RolapConnection connection) {
        if (role instanceof PredicateSecuredRole) {
            role = ((PredicateSecuredRole) role).role;
        }
        return role.hasPredicateGrants()
            ? new PredicateSecuredRole(role, connection)
            : role;
    }

    @Override
    public Access getAccess(Hierarchy hierarchy) {
        final Access access = role.getAccess(hierarchy);
        return access == Access.ALL && isSecured(hierarchy)
            ? Access.CUSTOM
            : access;
    }

    @Override
    public HierarchyAccess getAccessDetails(Hierarchy hierarchy) {
        HierarchyAccess details = role.getAccessDetails(hierarchy);
        if (!isSecured(hierarchy)
            || role.getAccess(hierarchy) == Access.NONE)
        {
            return details;
        }
        if (details == null || role.getAccess(hierarchy) == Access.ALL) {
            // Totals are complete: the grant already limits the rows that
            // they are computed from.
            details = RoleImpl.createAllAccess(hierarchy);
        }
        return new RoleImpl.DelegatingHierarchyAccess(details) {
            @Override
            public Access getAccess(Member member) {
                final Access access = hierarchyAccess.getAccess(member);
                return access == Access.NONE || isVisible(member)
                    ? access
                    : Access.NONE;
            }
        };
    }

    @Override
    public Access getAccess(Member member) {
        final Access access = role.getAccess(member);
        return access == Access.NONE || isVisible(member)
            ? access
            : Access.NONE;
    }

    @Override
    public boolean canAccess(OlapElement olapElement) {
        return role.canAccess(olapElement)
            && (!(olapElement instanceof Member)
                || isVisible((Member) olapElement));
    }

    private boolean isSecured(Hierarchy hierarchy) {
        for (Level level : hierarchy.getLevelList()) {
            if (level instanceof RolapCubeLevel
                && !securing((RolapCubeLevel) level).isEmpty())
            {
                return true;
            }
        }
        return false;
    }

    /**
     * Returns the measure groups that have a predicate grant and whose fact
     * table is the table that the level's key is read from.
     */
    private List<RolapMeasureGroup> securing(RolapCubeLevel level) {
        final List<RolapMeasureGroup> list = new ArrayList<RolapMeasureGroup>();
        if (level.isAll() || level.isMeasure() || level.getAttribute() == null)
        {
            return list;
        }
        final RolapCube cube = level.getHierarchy().getCube();
        if (cube == null) {
            return list;
        }
        for (RolapMeasureGroup measureGroup : cube.getMeasureGroups()) {
            for (RolapSchema.PhysColumn column
                : level.getAttribute().getKeyList())
            {
                if (column.relation == measureGroup.getFactRelation()
                    && !role.getPredicateGrants(
                        RolapSchemaLoader.predicateGrantKey(
                            cube.getName(), measureGroup.getName())).isEmpty())
                {
                    list.add(measureGroup);
                    break;
                }
            }
        }
        return list;
    }

    private boolean isVisible(Member member) {
        if (!(member instanceof RolapMember)
            || member.isAll()
            || member.isNull()
            || member.isMeasure()
            || member.isCalculated()
            || !(member.getLevel() instanceof RolapCubeLevel))
        {
            return true;
        }
        final RolapCubeLevel level = (RolapCubeLevel) member.getLevel();
        final List<RolapMeasureGroup> measureGroups = securing(level);
        return measureGroups.isEmpty()
            || visibleKeys(level, measureGroups).contains(
                normalize(((RolapMember) member).getKeyAsList()));
    }

    private synchronized Set<List<String>> visibleKeys(
        RolapCubeLevel level,
        List<RolapMeasureGroup> measureGroups)
    {
        final QueryParameterContext parameters =
            connection.getQueryParameterContext();
        final long now = System.nanoTime();
        VisibleKeys keys = visibleKeys.get(level);
        if (keys == null
            || keys.parameters != parameters
            || now - keys.time > MAX_AGE_NANOS)
        {
            keys =
                new VisibleKeys(
                    read(level, measureGroups, parameters), parameters, now);
            visibleKeys.put(level, keys);
        }
        return keys.keys;
    }

    private Set<List<String>> read(
        RolapCubeLevel level,
        List<RolapMeasureGroup> measureGroups,
        QueryParameterContext parameters)
    {
        final RolapSchema schema = connection.getSchema();
        final SqlQuery query = SqlQuery.newQuery(schema.getDialect(), null);
        query.setDistinct(true);
        final List<SqlStatement.Type> types =
            new ArrayList<SqlStatement.Type>();
        final List<RolapSchema.PhysColumn> columns =
            level.getAttribute().getKeyList();
        for (RolapSchema.PhysColumn column : columns) {
            if (column.relation != measureGroups.get(0).getFactRelation()) {
                // A key that is spread over several tables. We cannot say who
                // may see it.
                return new HashSet<List<String>>();
            }
            query.addSelect(column.toSql(), column.getInternalType());
            types.add(column.getInternalType());
        }
        for (RolapMeasureGroup measureGroup : measureGroups) {
            query.addFrom(
                measureGroup.getFactRelation(),
                measureGroup.getFactRelation().getAlias(),
                false);
            for (String where
                : PredicateGrantSqlFilter.whereFragments(
                    measureGroup, role, parameters, schema.getDialect()))
            {
                query.addWhere(where);
            }
        }

        final Set<List<String>> keys = new HashSet<List<String>>();
        final SqlStatement statement =
            RolapUtil.executeQuery(
                schema.getInternalConnection().getDataSource(),
                query.toString(),
                types, 0, 0,
                new Locus(
                    RolapUtil.executionFor(schema),
                    "PredicateSecuredRole.read",
                    "while reading the members that a role may see"),
                -1, -1, null);
        try {
            final Map<Object, SqlStatement.Accessor> accessors =
                statement.getAccessors();
            final ResultSet resultSet = statement.getResultSet();
            while (resultSet.next()) {
                ++statement.rowCount;
                final List<Object> key = new ArrayList<Object>();
                for (int i = 0; i < columns.size(); i++) {
                    key.add(accessors.get(i).get());
                }
                keys.add(normalize(key));
            }
        } catch (SQLException e) {
            throw statement.handle(e);
        } finally {
            statement.close();
        }
        return keys;
    }

    /** Makes keys comparable whatever type the driver gave them. */
    private static List<String> normalize(List<?> key) {
        final List<String> list = new ArrayList<String>(key.size());
        for (Object o : key) {
            if (o == null || o == RolapUtil.sqlNullValue) {
                list.add(null);
            } else if (o instanceof Number) {
                String s = o.toString();
                try {
                    final BigDecimal d = new BigDecimal(s);
                    s = d.signum() == 0
                        ? "0"
                        : d.stripTrailingZeros().toString();
                } catch (NumberFormatException e) {
                    // NaN or infinite
                }
                list.add(s);
            } else {
                list.add(o.toString());
            }
        }
        return list;
    }

    private static class VisibleKeys {
        final Set<List<String>> keys;
        final QueryParameterContext parameters;
        final long time;

        VisibleKeys(
            Set<List<String>> keys,
            QueryParameterContext parameters,
            long time)
        {
            this.keys = keys;
            this.parameters = parameters;
            this.time = time;
        }
    }
}

// End PredicateSecuredRole.java
