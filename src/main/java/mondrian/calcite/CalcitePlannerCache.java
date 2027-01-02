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

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import javax.sql.DataSource;
import org.apache.calcite.sql.SqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Process-wide cache of {@link CalciteSqlPlanner} instances keyed on JDBC
 * connection identity — {@code (jdbcUrl, catalog, schema, user)} probed once
 * via {@link DatabaseMetaData}.
 *
 * <p>Motivation (see {@code docs/reports/perf-investigation-y1.md}):
 * the planner embeds a {@link CalciteMondrianSchema} whose Calcite
 * {@code JdbcSchema} reflects JDBC metadata lazily on first use. On Postgres
 * each {@code DatabaseMetaData.getColumns()} round-trip costs ~1.5 s.
 * Previous call sites keyed the planner on {@code RolapStar} (or on
 * {@code DataSource} identity); Mondrian's per-query schema-cache flush
 * invalidates the {@code RolapStar}, so the warm {@code JdbcSchema} was
 * thrown away on every query. Keying on the underlying JDBC connection
 * identity means JDBC metadata reflection happens once per JVM per physical
 * database, surviving {@code RolapStar} churn.
 *
 * <p>The key probe opens one connection, reads four metadata fields, and
 * closes. That probe cost is paid once per call (not cached); the
 * {@code CalciteSqlPlanner} behind the resulting key is cached and reused.
 */
public final class CalcitePlannerCache {

    private static final Logger LOGGER =
        LoggerFactory.getLogger(CalcitePlannerCache.class);

    private static final ConcurrentMap<Key, CalciteSqlPlanner> CACHE =
        new ConcurrentHashMap<>();

    /**
     * JDBC identities whose product has no Calcite dialect mapping. Callers
     * are expected to fall back to the legacy SQL builder for these.
     * Caching here means the {@link DatabaseMetaData#getDatabaseProductName()}
     * probe runs at most once per identity even when the lookup miss path is
     * the steady state.
     */
    private static final Set<Key> UNSUPPORTED =
        ConcurrentHashMap.newKeySet();

    /**
     * JDBC identities for which the latest {@link CalciteMondrianSchema}
     * build raised {@link CalciteMondrianSchema.JdbcSchemaNotReadyException}.
     * Tracked only to suppress duplicate WARN lines while the underlying
     * backing store is still initialising — the key is dropped on the first
     * successful build. Unlike {@link #UNSUPPORTED} entries, these are
     * <em>not</em> sticky: every miss retries the build until it succeeds
     * (or the database keeps returning empty metadata forever, in which
     * case one WARN line per JVM lifetime is acceptable noise).
     */
    private static final Set<Key> NOT_READY_WARNED =
        ConcurrentHashMap.newKeySet();

    private CalcitePlannerCache() {
        // utility
    }

    /**
     * Returns a planner for {@code ds}, building (and caching) one if this
     * is the first call for a given JDBC identity.
     */
    public static CalciteSqlPlanner plannerFor(DataSource ds) {
        return plannerFor(ds, null);
    }

    /**
     * Returns a planner for {@code ds} and, if {@code rolapSchema} is
     * non-null, builds and attaches an {@link MvRegistry} reflecting
     * the schema's declared {@code <MeasureGroup type='aggregate'>}
     * definitions.
     *
     * <p>The registry is built once per cache miss; a subsequent call
     * with a different {@code rolapSchema} for the same JDBC identity
     * does <strong>not</strong> replace the registry — we assume a
     * given physical database serves one effective schema at a time
     * within a JVM lifetime (which matches Mondrian's RolapSchema
     * pool semantics).
     */
    public static CalciteSqlPlanner plannerFor(
        DataSource ds,
        mondrian.rolap.RolapSchema rolapSchema)
    {
        boolean diag = Boolean.getBoolean("mondrian.calcite.trace");
        // Relations the Mondrian schema declares but the database does not
        // have. They are part of the cache key: two schemas on the same
        // database may declare different inline tables under the same alias,
        // and must not share a planner. Schemas with none produce an empty
        // digest, so the key is byte-for-byte what it always was.
        final java.util.List<VirtualRelation> virtuals =
            VirtualRelation.fromSchema(rolapSchema);
        Key key =
            Key.from(
                ds,
                VirtualRelation.digestOf(virtuals),
                schemaIdentity(rolapSchema));
        if (UNSUPPORTED.contains(key)) {
            if (diag) {
                System.err.println(
                    "[calcite-cache] cached miss for " + key);
            }
            return null;
        }
        CalciteSqlPlanner planner = CACHE.get(key);
        if (planner == null) {
            SqlDialect dialect;
            try {
                dialect = CalciteDialectMap.forDataSource(ds);
            } catch (RuntimeException e) {
                if (diag) {
                    System.err.println(
                        "[calcite-cache] forDataSource threw: " + e
                        + " for " + key);
                }
                throw e;
            }
            if (diag) {
                System.err.println(
                    "[calcite-cache] dialect="
                    + (dialect == null
                        ? "null"
                        : dialect.getClass().getName())
                    + " for " + key);
            }
            if (dialect == null) {
                UNSUPPORTED.add(key);
                return null;
            }
            // Race-tolerant: putIfAbsent picks a winner if two threads
            // hit this branch simultaneously for the same key.
            CalciteSqlPlanner built;
            try {
                built = build(ds, rolapSchema, dialect, virtuals);
            } catch (CalciteMondrianSchema.JdbcSchemaNotReadyException re) {
                // Backing JDBC source not yet ready (H2 .mv.db lazy load,
                // pool warmup race). Do NOT cache and do NOT mark as
                // UNSUPPORTED — the next call should retry. See issue #30.
                if (NOT_READY_WARNED.add(key)) {
                    String msg =
                        "[calcite-cache] JdbcSchema not ready for " + key
                        + " — falling back to legacy SQL builder for "
                        + "this call. Will retry on next request. "
                        + "Details: " + re.getMessage();
                    LOGGER.warn(msg);
                    if (diag) {
                        System.err.println(msg);
                    }
                }
                return null;
            }
            CalciteSqlPlanner prior = CACHE.putIfAbsent(key, built);
            planner = prior != null ? prior : built;
            // First successful build for this key — silence any future
            // not-ready warnings (the cache will be hit from here on).
            NOT_READY_WARNED.remove(key);
        }
        // Late-bind the registry if the first caller didn't have a
        // RolapSchema (e.g. SqlStatisticsProvider's cardinality probe
        // fires before any tuple-read or segment-load). Otherwise
        // MaterializedViewRule has nothing to match against.
        // Late-bind the registry if the first caller didn't have a
        // RolapSchema (e.g. SqlStatisticsProvider's cardinality probe
        // fires before any tuple-read or segment-load). Also retry if
        // the registry was built but came out empty (the first call
        // may have arrived before cube-loading completed). Once
        // non-empty, we stop rebuilding.
        if (rolapSchema != null
            && (planner.mvRegistry() == null
                || planner.mvRegistry().size() == 0))
        {
            try {
                MvRegistry registry =
                    MvRegistry.fromSchema(rolapSchema, planner.schema());
                // Only install if populated — otherwise keep probing
                // on future calls. Non-destructive to any
                // already-populated registry.
                if (registry.size() > 0) {
                    planner.attachMvRegistry(registry);
                }
            } catch (RuntimeException re) {
                // purely additive; ignore
            }
        }
        return planner;
    }

    /**
     * Identity of the Mondrian schema a planner is built for, or a marker for
     * "no schema" when the caller has none.
     *
     * <p>A planner holds a {@link CalciteMondrianSchema}, which reflects the
     * database ONCE. Two Mondrian schemas can share a JDBC identity and yet
     * see different tables -- most obviously when one of them creates its
     * tables after the other's planner was built, at which point scanning
     * them fails with "Table not found" for the life of the JVM. Keying on
     * the schema as well means each gets a planner that reflected the
     * database when that schema first needed one.
     *
     * @param rolapSchema Schema, may be null
     * @return stable identity string
     */
    private static String schemaIdentity(
        mondrian.rolap.RolapSchema rolapSchema)
    {
        if (rolapSchema == null) {
            return "";
        }
        final Object checksum = rolapSchema.getContentChecksum();
        return checksum == null
            ? "schema@" + System.identityHashCode(rolapSchema)
            : checksum.toString();
    }

    private static CalciteSqlPlanner build(
        DataSource ds,
        mondrian.rolap.RolapSchema rolapSchema,
        SqlDialect dialect,
        java.util.List<VirtualRelation> virtuals)
    {
        CalciteMondrianSchema schema =
            new CalciteMondrianSchema(ds, "mondrian", virtuals);
        CalciteSqlPlanner planner = new CalciteSqlPlanner(
            schema, dialect);
        if (rolapSchema != null) {
            try {
                planner.attachMvRegistry(
                    MvRegistry.fromSchema(rolapSchema, schema));
            } catch (RuntimeException re) {
                // MV registry is purely additive — never fail planner
                // construction because of an MV build surprise.
            }
        }
        return planner;
    }

    /** Test seam: drop every cached planner and unsupported-key entry. */
    public static void clear() {
        CACHE.clear();
        UNSUPPORTED.clear();
        NOT_READY_WARNED.clear();
    }

    /** Test seam: how many planners are currently cached. */
    public static int size() {
        return CACHE.size();
    }

    /** Masks passwords and the like in a JDBC URL. */
    public static String redact(String url) {
        return Key.redactJdbcUrl(url);
    }

    /**
     * JDBC identity — {@code (url, catalog, schema, user)} probed from
     * {@link DatabaseMetaData}. If any probe field is unavailable (driver
     * returns {@code null} or throws) we substitute an empty string, so the
     * key still hashes deterministically. The {@link DataSource} reference
     * itself is <strong>not</strong> part of the key — intentionally, so
     * that two {@code DataSource} wrappers pointing at the same physical
     * database share a planner and hence a warm schema.
     */
    static final class Key {
        final String url;
        final String catalog;
        final String schema;
        final String user;
        /** Digest of the Mondrian-only relations the planner was built with
         *  (see {@link VirtualRelation#digestOf}). Empty when the schema
         *  declares none, which is the common case. */
        final String virtuals;
        /** Identity of the Mondrian schema; see {@link #schemaIdentity}. */
        final String mondrianSchema;

        private Key(
            String url, String catalog, String schema, String user,
            String virtuals, String mondrianSchema)
        {
            this.url = url == null ? "" : url;
            this.catalog = catalog == null ? "" : catalog;
            this.schema = schema == null ? "" : schema;
            this.user = user == null ? "" : user;
            this.virtuals = virtuals == null ? "" : virtuals;
            this.mondrianSchema =
                mondrianSchema == null ? "" : mondrianSchema;
        }

        static Key from(DataSource ds) {
            return from(ds, "", "");
        }

        static Key from(
            DataSource ds, String virtuals, String mondrianSchema)
        {
            String url = "";
            String catalog = "";
            String schema = "";
            String user = "";
            try (Connection c = ds.getConnection()) {
                DatabaseMetaData md = c.getMetaData();
                url = safeProbe(() -> md.getURL());
                user = safeProbe(() -> md.getUserName());
                catalog = safeProbe(() -> c.getCatalog());
                // Some drivers (and reflection-proxy wrappers used in the
                // test harness) don't implement getSchema() and surface an
                // AbstractMethodError through the proxy. Swallow that too.
                schema = safeProbe(() -> c.getSchema());
            } catch (SQLException e) {
                // Fallback: key on DataSource identity so we at least cache
                // within this DataSource lifetime. Should be vanishingly
                // rare — ds.getConnection() failing means nothing downstream
                // is going to work anyway.
                return new Key(
                    "ds@" + System.identityHashCode(ds), "", "", "",
                    virtuals, mondrianSchema);
            }
            return new Key(
                url, catalog, schema, user, virtuals, mondrianSchema);
        }

        /** Functional interface for a metadata probe that may throw anything. */
        private interface Probe {
            String call() throws Throwable;
        }

        private static String safeProbe(Probe p) {
            try {
                String v = p.call();
                return v == null ? "" : v;
            } catch (Throwable t) {
                return "";
            }
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof Key)) {
                return false;
            }
            Key k = (Key) o;
            return url.equals(k.url)
                && catalog.equals(k.catalog)
                && schema.equals(k.schema)
                && user.equals(k.user)
                && virtuals.equals(k.virtuals)
                && mondrianSchema.equals(k.mondrianSchema);
        }

        @Override
        public int hashCode() {
            return Objects.hash(
                url, catalog, schema, user, virtuals, mondrianSchema);
        }

        @Override
        public String toString() {
            return "CalcitePlannerCache.Key{"
                + "url=" + redactJdbcUrl(url)
                + ", catalog=" + catalog
                + ", schema=" + schema
                + ", user=" + user
                + (virtuals.isEmpty() ? "" : ", virtuals=" + virtuals)
                + (mondrianSchema.isEmpty()
                    ? "" : ", mondrianSchema=" + mondrianSchema)
                + "}";
        }

        /**
         * Mask sensitive {@code key=value} segments inside a JDBC URL
         * for safe logging (saiku-cloud#627).
         *
         * <p>JDBC URLs are constructed by Simba / Snowflake / other
         * drivers as {@code host;k1=v1;k2=v2} (semicolon-separated) or
         * {@code host?k1=v1&k2=v2} (query-string-separated). Several of
         * those {@code key=}s carry credentials in plaintext:
         *
         * <ul>
         *   <li>{@code OAuthPvtKey} (BigQuery Simba JDBC, service-
         *       account flow) — a full RSA private key, ~1.7 KB of
         *       base64 between {@code -----BEGIN PRIVATE KEY-----}
         *       / {@code -----END PRIVATE KEY-----} markers.</li>
         *   <li>{@code OAuthClientSecret} / {@code OAuthRefreshToken}
         *       / {@code AccessToken} (BigQuery Simba JDBC, OAuth
         *       interactive flows).</li>
         *   <li>{@code password} / {@code pwd} (generic JDBC).</li>
         * </ul>
         *
         * <p>Before this method, {@link Key#toString()} embedded the
         * full URL verbatim. The 2026-05-26 incident
         * (saiku-cloud#627) found a customer's BigQuery service-
         * account private key in the engine log — and then in Loki
         * because the engine's stdout is slurped by promtail. That's
         * a credential exposure even for read-only operators.
         *
         * <p>The redaction preserves the rest of the URL (host,
         * dataset name, project id, OAuthType, etc.) so the cache
         * key is still recognisable in diagnostic logs. Only the
         * sensitive values are replaced with {@code <redacted>}.
         *
         * <p>Case-insensitive on key names (Snowflake JDBC is
         * case-sensitive; BigQuery Simba is too — but operators
         * occasionally hand-edit URLs with different cases). The
         * over-match cost is benign: redacting an extra {@code .password}
         * never leaks data; under-matching a sensitive key would.
         *
         * @param url the raw JDBC URL (may be null or empty)
         * @return the URL with sensitive {@code key=value} segments
         *         replaced by {@code key=<redacted>}
         */
        static String redactJdbcUrl(String url) {
            if (url == null || url.isEmpty()) {
                return url == null ? "" : url;
            }
            String redacted = url;
            for (String sensitive : SENSITIVE_URL_KEYS) {
                redacted = redactKey(redacted, sensitive);
            }
            return redacted;
        }

        /**
         * Names of URL parameters whose values must NEVER hit a log.
         * Add new entries here as we observe leakage from additional
         * driver shapes. Case-insensitive on match (see
         * {@link #redactKey}).
         */
        private static final String[] SENSITIVE_URL_KEYS = {
            "OAuthPvtKey",
            "OAuthClientSecret",
            "OAuthRefreshToken",
            "AccessToken",
            "password",
            "pwd",
            "PrivateKey",
            "OAuthAccessToken"
        };

        /**
         * Replace every {@code key=...} segment with
         * {@code key=<redacted>}, terminating the value at the next
         * URL delimiter ({@code ;}, {@code &}, end-of-string).
         *
         * <p>Special handling for the BigQuery {@code OAuthPvtKey}
         * shape where the value spans multiple lines (PEM-encoded
         * private key with embedded newlines): the value runs until
         * the next {@code ;} delimiter even across newlines.
         *
         * <p>Implementation: find {@code key=} at a delimiter
         * boundary, walk to the next delimiter, replace the entire
         * range with {@code key=<redacted>}.
         */
        private static String redactKey(String url, String key) {
            StringBuilder out = new StringBuilder(url.length());
            String lowerUrl = url.toLowerCase(java.util.Locale.ROOT);
            String lowerKey = key.toLowerCase(java.util.Locale.ROOT) + "=";
            int cursor = 0;
            while (cursor < url.length()) {
                int matchStart = lowerUrl.indexOf(lowerKey, cursor);
                if (matchStart < 0) {
                    out.append(url, cursor, url.length());
                    break;
                }
                // Reject mid-token matches: previous char must be a
                // delimiter, opening separator, or jdbc-subprotocol
                // marker. Otherwise this is e.g. "RolesPwd=" matching
                // "Pwd=" inside it.
                if (matchStart > 0) {
                    char prev = url.charAt(matchStart - 1);
                    if (prev != ';' && prev != '&' && prev != '?'
                        && prev != ':' && prev != '/' && prev != '\n') {
                        // Skip past this false match and keep looking.
                        cursor = matchStart + lowerKey.length();
                        continue;
                    }
                }
                out.append(url, cursor, matchStart);
                // Re-emit the key name in its original case (so the
                // log still reads as the customer's URL shape).
                out.append(url, matchStart, matchStart + key.length());
                out.append("=<redacted>");
                // Walk past the value to the next delimiter.
                int valEnd = matchStart + key.length() + 1; // skip key + '='
                while (valEnd < url.length()) {
                    char c = url.charAt(valEnd);
                    if (c == ';' || c == '&') {
                        break;
                    }
                    valEnd++;
                }
                cursor = valEnd;
            }
            return out.toString();
        }
    }
}

// End CalcitePlannerCache.java
