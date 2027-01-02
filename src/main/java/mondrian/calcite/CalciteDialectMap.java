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

import mondrian.spi.impl.StringLiteralStyle;

import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlDialectFactory;
import org.apache.calcite.sql.SqlDialectFactoryImpl;
import org.apache.calcite.sql.dialect.AnsiSqlDialect;
import org.apache.calcite.sql.dialect.BigQuerySqlDialect;
import org.apache.calcite.sql.dialect.H2SqlDialect;
import org.apache.calcite.sql.dialect.HsqldbSqlDialect;
import org.apache.calcite.sql.dialect.PostgresqlSqlDialect;
import org.apache.calcite.sql.dialect.DuckDBSqlDialect;
import org.apache.calcite.sql.dialect.RedshiftSqlDialect;
import org.apache.calcite.sql.dialect.HiveSqlDialect;
import org.apache.calcite.sql.dialect.PrestoSqlDialect;
import org.apache.calcite.sql.dialect.ExasolSqlDialect;
import org.apache.calcite.sql.dialect.SparkSqlDialect;
import org.apache.calcite.sql.dialect.PhoenixSqlDialect;
import org.apache.calcite.sql.dialect.LucidDbSqlDialect;
import org.apache.calcite.sql.dialect.MysqlSqlDialect;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.sql.DataSource;

/**
 * Maps Mondrian-reported JDBC database product names to Calcite
 * {@link SqlDialect} instances configured for SQL emission compatible with
 * Mondrian's FoodMart fixture.
 *
 * <p>Resolution order:
 * <ol>
 *   <li>Hand-curated entries for HSQLDB and PostgreSQL — these get special
 *       dialect subclasses that the legacy code paths assumed (HSQLDB needs
 *       forced quoting because the FoodMart fixture is populated via
 *       Mondrian's legacy SqlQuery builder, which quotes every identifier;
 *       Postgres uses Calcite's stock {@code PostgresqlSqlDialect.DEFAULT}).
 *   <li>Calcite's built-in {@link SqlDialectFactoryImpl}, which auto-resolves
 *       Oracle, MS SQL Server, Snowflake, ClickHouse, DB2, Vertica, Derby
 *       and more. The auto-detected dialect is rebuilt by
 *       {@link #forceQuoting} to quote every identifier with a double
 *       quote — case-folding databases (Oracle, DB2 → UPPER) would
 *       otherwise case-mangle the FoodMart fixture's lowercase table names.
 *       That rebuild keeps none of the product dialect's own unparse, which
 *       is why MySQL (backtick quoting, no {@code NULLS LAST}) is curated
 *       above instead (saiku#1886).
 *   <li>Truly unknown products (Calcite returns {@code AnsiSqlDialect} as its
 *       "I don't know" sentinel) → {@code null}, signalling per-datasource
 *       fallback to the legacy Mondrian SQL builder.
 * </ol>
 */
public final class CalciteDialectMap {
    private static final Logger LOGGER =
        LoggerFactory.getLogger(CalciteDialectMap.class);

    /**
     * Product names we have already logged "no Calcite dialect, falling
     * back to legacy" for. Prevents spamming the log every time a query
     * runs against an unsupported database.
     */
    private static final Set<String> WARNED_PRODUCTS =
        ConcurrentHashMap.newKeySet();

    private CalciteDialectMap() {}

    /**
     * Resolves a Calcite {@link SqlDialect} for the given JDBC
     * {@link DataSource} by reading the database product name directly from
     * {@link DatabaseMetaData}.
     *
     * <p>Returns {@code null} when the JDBC product does not map to a
     * supported Calcite dialect (e.g. H2). Callers must treat {@code null}
     * as a signal to fall back to the legacy Mondrian SQL builder for
     * <em>that</em> datasource; the global {@code mondrian.backend=calcite}
     * flag continues to apply to other datasources that do map cleanly.
     * A one-shot WARN line is emitted per unsupported product name so the
     * fallback is observable but doesn't spam.
     */
    public static SqlDialect forDataSource(DataSource ds) {
        if (ds == null) {
            throw new IllegalArgumentException("null DataSource");
        }
        try (Connection conn = ds.getConnection()) {
            DatabaseMetaData md = conn.getMetaData();
            String product = md.getDatabaseProductName();
            SqlDialect dialect = forProductNameOrNull(product);
            if (dialect == null) {
                // Fall through to Calcite's built-in dialect factory so we
                // don't have to hand-curate every database. The factory
                // returns AnsiSqlDialect as its "I don't know" sentinel.
                SqlDialect autoDetected =
                    SqlDialectFactoryImpl.INSTANCE.create(md);
                if (autoDetected != null
                    && !(autoDetected instanceof AnsiSqlDialect))
                {
                    dialect = forceQuoting(
                        autoDetected, StringLiteralStyle.of(product, conn));
                }
            }
            if (dialect == null && WARNED_PRODUCTS.add(product)) {
                String msg =
                    "[mondrian-calcite] No Calcite SqlDialect mapping for "
                    + "JDBC product '" + product + "' — falling back to "
                    + "the legacy Mondrian SQL builder for this "
                    + "datasource. Calcite cross-DB features (translator "
                    + "coverage, LIMIT n emission, MV rewrite) will NOT "
                    + "be active. To enable: add a hand-curated entry to "
                    + "mondrian.calcite.CalciteDialectMap"
                    + ".forProductNameOrNull(), or file an issue at "
                    + "https://github.com/spiculedata/mondrian-saiku/issues "
                    + "with the JDBC product name above.";
                LOGGER.warn(msg);
                // log4j is unconfigured in many deployments and the WARN
                // line above won't surface anywhere. Also print once to
                // System.err so the user sees the silent-skip explicitly.
                System.err.println(msg);
            }
            return dialect;
        } catch (SQLException e) {
            throw new RuntimeException(
                "CalciteDialectMap.forDataSource: failed to read "
                + "DatabaseMetaData.getDatabaseProductName()", e);
        }
    }

    /**
     * Wraps a Calcite-auto-detected dialect in a thin subclass that forces
     * quoting on every identifier. The FoodMart fixture uses lowercase
     * delimited table names; case-folding databases (Oracle, HSQLDB, DB2)
     * would otherwise look for UPPER-CASE versions and fail. Quoted
     * identifiers preserve case on every database, matching what Mondrian's
     * legacy {@code SqlQuery} builder has always done.
     *
     * <p>{@link SqlDialect#getContext()} is not public in Calcite 1.41, so
     * we synthesize a fresh {@link SqlDialect.Context} from
     * {@link SqlDialect#EMPTY_CONTEXT}, copying over the database product
     * and the few introspectable properties from {@code base} that
     * downstream Calcite code may check. Class-level overrides on {@code base}
     * (custom function unparse, dialect-specific pagination syntax, etc.) are
     * <em>not</em> inherited — for FoodMart SELECT/GROUP BY/WHERE/JOIN that
     * is sufficient. Add a hand-curated entry in {@link #forProductNameOrNull}
     * above for any database that needs richer dialect-specific unparse.
     */
    private static SqlDialect forceQuoting(
        SqlDialect base,
        StringLiteralStyle style)
    {
        SqlDialect.Context ctx = SqlDialect.EMPTY_CONTEXT
            .withDatabaseProduct(base.getDatabaseProduct())
            .withNullCollation(base.getNullCollation())
            .withConformance(base.getConformance())
            .withIdentifierQuoteString("\"")
            .withCaseSensitive(true);
        return new SqlDialect(ctx) {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }

            @Override
            public void quoteStringLiteral(
                StringBuilder buf,
                String charsetName,
                String val)
            {
                if (!writeString(style, buf, val)) {
                    super.quoteStringLiteral(buf, charsetName, val);
                }
            }
        };
    }

    /**
     * A {@link SqlDialectFactory} that delegates to
     * {@link #forProductNameOrNull(String)} for the JDBC product name
     * exposed by {@link DatabaseMetaData}. Falls back to Calcite's
     * built-in {@link SqlDialectFactoryImpl} only when this map
     * doesn't recognise the product — and ALWAYS wraps the
     * auto-detected dialect in {@link #forceQuoting} so case-folding
     * databases don't case-mangle the FoodMart fixture's lowercase
     * identifiers.
     *
     * <p>Use this when constructing Calcite's
     * {@code org.apache.calcite.adapter.jdbc.JdbcSchema} (e.g. via
     * {@code JdbcSchema.create(parentSchema, name, dataSource,
     * AS_SQL_DIALECT_FACTORY, catalog, schema)}). Without this
     * factory, JdbcSchema falls through to
     * {@code SqlDialectFactoryImpl.INSTANCE} which throws "cannot
     * deduce null collation" on drivers whose DatabaseMetaData
     * doesn't expose a recognised product name — Google BigQuery
     * (Simba JDBC) being the canonical case (saiku-cloud#589).
     */
    public static final SqlDialectFactory AS_SQL_DIALECT_FACTORY =
        new SqlDialectFactory() {
            @Override
            public SqlDialect create(DatabaseMetaData md) {
                try {
                    String product = md.getDatabaseProductName();
                    SqlDialect curated = forProductNameOrNull(product);
                    if (curated != null) {
                        return curated;
                    }
                } catch (SQLException ignored) {
                    // fall through to Calcite's factory
                }
                SqlDialect auto;
                try {
                    auto = SqlDialectFactoryImpl.INSTANCE.create(md);
                } catch (IllegalArgumentException e) {
                    // Calcite's factory throws "cannot deduce null
                    // collation" on some drivers. Without a curated
                    // entry we have nothing better to return — pick
                    // a safe fallback that won't crash downstream
                    // SQL emission. AnsiSqlDialect with forced
                    // quoting matches what forDataSource returns.
                    return forceQuoting(AnsiSqlDialect.DEFAULT, styleOf(md));
                }
                if (auto == null || auto instanceof AnsiSqlDialect) {
                    return forceQuoting(AnsiSqlDialect.DEFAULT, styleOf(md));
                }
                return forceQuoting(auto, styleOf(md));
            }
        };

    /**
     * Strict variant: throws {@link IllegalArgumentException} if the
     * product name is unknown. Retained for callers that genuinely require
     * a dialect to proceed (e.g. tests asserting we can handle a target
     * database). Production code paths should prefer
     * {@link #forProductNameOrNull(String)}.
     */
    public static SqlDialect forProductName(String product) {
        SqlDialect dialect = forProductNameOrNull(product);
        if (dialect == null) {
            throw new IllegalArgumentException(
                "No hand-curated Calcite SqlDialect mapping for JDBC product '"
                + product + "'. See forProductNameOrNull for the curated "
                + "products; for any other product call forDataSource(ds) "
                + "instead — it delegates to Calcite's SqlDialectFactoryImpl "
                + "for auto-detection.");
        }
        return dialect;
    }

    /**
     * Returns the Calcite {@link SqlDialect} mapped to {@code product}, or
     * {@code null} if no mapping exists. Does NOT log — callers control
     * whether unsupported is normal (return null, fall back) or surprising
     * (throw).
     */
    public static SqlDialect forProductNameOrNull(String product) {
        if (product == null) {
            return null;
        }
        String p = product.toLowerCase(java.util.Locale.ROOT);
        if (p.contains("hsql")) {
            return QUOTING_HSQLDB;
        }
        if (p.contains("postgres")) {
            return POSTGRESQL;
        }
        if (p.contains("duckdb")) {
            return QUOTING_DUCKDB;
        }
        // MySQL (saiku#1886). Auto-detection does find MysqlSqlDialect,
        // but forceQuoting() then rebuilt it as a bare SqlDialect: ANSI
        // double quotes and none of MySQL's unparse (NULLS LAST, FETCH
        // NEXT emitted verbatim), so MySQL rejected the SQL. Keep the real
        // dialect and its backticks, and force quoting as everywhere else.
        // Exact match on purpose: "MariaDB" (MariaDB Connector/J) is not
        // mapped, because this map also feeds CalciteBackedDialectFactory
        // for the legacy SQL builder, which would then emit NULLS LAST to
        // MariaDB; that needs its own change and a run against MariaDB.
        if (p.equals("mysql")) {
            return QUOTING_MYSQL;
        }
        // H2: Calcite's factory flattens it to AnsiSqlDialect (product
        // UNKNOWN), which loses the DatabaseProduct.H2 that #104's
        // PERCENTILE_CONT dialect check relies on. The demo runs on H2, so
        // curate it explicitly to keep the product.
        if (p.equals("h2")) {
            return QUOTING_H2;
        }
        // Calcite ships SqlDialect subclasses for these, but
        // SqlDialectFactoryImpl.create(md) doesn't match the JDBC
        // product-name string returned by their official drivers, so
        // without explicit entries here they would silently fall back
        // to the legacy Mondrian SQL builder.
        if (p.contains("redshift")) {
            return QUOTING_REDSHIFT;
        }
        if (p.contains("hive")) {
            return QUOTING_HIVE;
        }
        if (p.contains("trino")) {
            return QUOTING_TRINO;
        }
        if (p.contains("exasol")) {
            return QUOTING_EXASOL;
        }
        // Apache Spark JDBC driver returns "Spark SQL" — Calcite's
        // factory only matches the exact "SPARK" case.
        if (p.contains("spark")) {
            return QUOTING_SPARK;
        }
        // Apache Phoenix driver returns "Apache Phoenix" — Calcite's
        // factory only matches the exact "PHOENIX" case.
        if (p.contains("phoenix")) {
            return QUOTING_PHOENIX;
        }
        if (p.contains("luciddb")) {
            return QUOTING_LUCIDDB;
        }
        // BigQuery — Google's Simba JDBC driver returns
        // "Google BigQuery" as the database product name. Calcite ships
        // BigQuerySqlDialect but its SqlDialectFactoryImpl auto-detect
        // matches the exact "BigQuery" prefix only (saiku-cloud#589). The
        // auto-detect fallback in forDataSource() also throws
        // "cannot deduce null collation" before reaching the dialect
        // factory's product-name switch, so we MUST hand-curate this.
        if (p.contains("bigquery")) {
            return QUOTING_BIGQUERY;
        }
        return null;
    }

    private static StringLiteralStyle styleOf(DatabaseMetaData md) {
        try {
            return StringLiteralStyle.of(
                md.getDatabaseProductName(), md.getConnection());
        } catch (SQLException e) {
            return StringLiteralStyle.DOUBLED;
        }
    }

    /**
     * Writes a string literal, unless Calcite's own way is right for the
     * database. Calcite escapes the quote and nothing else, and has a form
     * {@code u&'...'} for other than ASCII that only some databases know.
     */
    private static boolean writeString(
        StringLiteralStyle style,
        StringBuilder buf,
        String val)
    {
        if (style == StringLiteralStyle.STANDARD
            || style == StringLiteralStyle.POSTGRES
            && !(val.indexOf('\\') >= 0
                 && val.chars().allMatch(c -> c < 128)))
        {
            return false;
        }
        style.quote(buf, val);
        return true;
    }

    /** PostgreSQL, whatever {@code standard_conforming_strings} says. */
    private static final SqlDialect POSTGRESQL =
        new PostgresqlSqlDialect(PostgresqlSqlDialect.DEFAULT_CONTEXT) {
            @Override
            public void quoteStringLiteral(
                StringBuilder buf,
                String charsetName,
                String val)
            {
                if (!writeString(StringLiteralStyle.POSTGRES, buf, val)) {
                    super.quoteStringLiteral(buf, charsetName, val);
                }
            }
        };

    /**
     * HSQLDB dialect whose {@code identifierNeedsQuote} returns true for
     * every identifier, so unparsed SQL matches the case-sensitive
     * delimited form used by the FoodMart fixture.
     */
    private static final SqlDialect QUOTING_HSQLDB =
        new HsqldbSqlDialect(
            HsqldbSqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }
        };

    /**
     * DuckDB dialect with the same force-quote treatment as HSQLDB.
     * Calcite 1.41's {@link org.apache.calcite.sql.SqlDialectFactoryImpl}
     * does not auto-detect DuckDB from the JDBC product name; without a
     * hand-curated entry here the planner cache silently falls through to
     * the legacy Mondrian SQL builder and the Calcite path is never
     * exercised against DuckDB. FoodMart's quoted lowercase table names
     * require the same forced-quoting behaviour as HSQLDB / Postgres.
     */
    private static final SqlDialect QUOTING_DUCKDB =
        new DuckDBSqlDialect(
            DuckDBSqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }
        };

    /** MySQL dialect with force-quoting. Keeps
     *  {@link MysqlSqlDialect}'s own identifier quote (backtick) rather
     *  than the double quote the other entries use: MySQL only accepts
     *  double-quoted identifiers in ANSI_QUOTES mode. */
    private static final SqlDialect QUOTING_MYSQL =
        new MysqlSqlDialect(MysqlSqlDialect.DEFAULT_CONTEXT) {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }

            @Override
            public void quoteStringLiteral(
                StringBuilder buf,
                String charsetName,
                String val)
            {
                if (!writeString(StringLiteralStyle.DOUBLED, buf, val)) {
                    super.quoteStringLiteral(buf, charsetName, val);
                }
            }
        };

    /** H2 dialect with force-quoting, preserving {@code DatabaseProduct.H2}
     *  (Calcite's factory otherwise flattens H2 to a product-less
     *  AnsiSqlDialect). Needed so #104 recognises H2 as a PERCENTILE_CONT
     *  backend — the demo's datasource. */
    private static final SqlDialect QUOTING_H2 =
        new H2SqlDialect(
            H2SqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }
        };

    /** Amazon Redshift — Calcite ships {@link RedshiftSqlDialect} but its
     *  {@link org.apache.calcite.sql.SqlDialectFactoryImpl} doesn't match
     *  the "Amazon Redshift" product-name string returned by the official
     *  JDBC driver. */
    private static final SqlDialect QUOTING_REDSHIFT =
        new RedshiftSqlDialect(
            RedshiftSqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }

            @Override
            public void quoteStringLiteral(
                StringBuilder buf,
                String charsetName,
                String val)
            {
                if (!writeString(StringLiteralStyle.DOUBLED, buf, val)) {
                    super.quoteStringLiteral(buf, charsetName, val);
                }
            }
        };

    /** Apache Hive — auto-detect misses the "Apache Hive" product name. */
    private static final SqlDialect QUOTING_HIVE =
        new HiveSqlDialect(
            HiveSqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }

            @Override
            public void quoteStringLiteral(
                StringBuilder buf,
                String charsetName,
                String val)
            {
                if (!writeString(StringLiteralStyle.BACKSLASH, buf, val)) {
                    super.quoteStringLiteral(buf, charsetName, val);
                }
            }
        };

    /** Trino — auto-detect recognises "Presto" (Trino's predecessor) but
     *  not "Trino" itself. The PrestoSqlDialect is the right emit target
     *  for both. */
    private static final SqlDialect QUOTING_TRINO =
        new PrestoSqlDialect(
            PrestoSqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }
        };

    /** Exasol — auto-detect misses the "EXASolution" product name. */
    private static final SqlDialect QUOTING_EXASOL =
        new ExasolSqlDialect(
            ExasolSqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }
        };

    /** Apache Spark — JDBC driver returns "Spark SQL"; Calcite's factory
     *  switch only matches exact "SPARK". */
    private static final SqlDialect QUOTING_SPARK =
        new SparkSqlDialect(
            SparkSqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }

            @Override
            public void quoteStringLiteral(
                StringBuilder buf,
                String charsetName,
                String val)
            {
                if (!writeString(StringLiteralStyle.BACKSLASH, buf, val)) {
                    super.quoteStringLiteral(buf, charsetName, val);
                }
            }
        };

    /** Apache Phoenix — driver returns "Apache Phoenix"; Calcite's
     *  factory switch only matches exact "PHOENIX". */
    private static final SqlDialect QUOTING_PHOENIX =
        new PhoenixSqlDialect(
            PhoenixSqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }

            @Override
            public void quoteStringLiteral(
                StringBuilder buf,
                String charsetName,
                String val)
            {
                if (!writeString(StringLiteralStyle.DOUBLED, buf, val)) {
                    super.quoteStringLiteral(buf, charsetName, val);
                }
            }
        };

    /** LucidDB — abandoned project but Calcite still ships the dialect.
     *  Included for completeness; no warranty as to runtime correctness. */
    private static final SqlDialect QUOTING_LUCIDDB =
        new LucidDbSqlDialect(
            LucidDbSqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("\""))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }
        };

    /** BigQuery — Google's Simba JDBC driver returns
     *  "Google BigQuery" as the product name; Calcite's
     *  SqlDialectFactoryImpl.create() matches the exact "BigQuery"
     *  prefix only AND throws "cannot deduce null collation" on the
     *  null-collation deduction step before reaching the dialect
     *  switch (saiku-cloud#589). Without this hand-curated entry,
     *  forDataSource() bubbles up the IllegalArgumentException and
     *  the whole datasource fails to load. */
    private static final SqlDialect QUOTING_BIGQUERY =
        new BigQuerySqlDialect(
            BigQuerySqlDialect.DEFAULT_CONTEXT
                .withIdentifierQuoteString("`"))
        {
            @Override
            protected boolean identifierNeedsQuote(String val) {
                return true;
            }

            @Override
            public void quoteStringLiteral(
                StringBuilder buf,
                String charsetName,
                String val)
            {
                if (!writeString(StringLiteralStyle.BACKSLASH, buf, val)) {
                    super.quoteStringLiteral(buf, charsetName, val);
                }
            }
        };
}
