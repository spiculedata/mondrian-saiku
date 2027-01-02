/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2027 Spicule LTD
* All Rights Reserved.
*/
package mondrian.spi;

import mondrian.calcite.CalciteBackedDialectFactory;
import mondrian.calcite.CalciteDialectMap;
import mondrian.spi.impl.HiveDialect;
import mondrian.spi.impl.JdbcDialectImpl;
import mondrian.spi.impl.PostgreSqlDialect;
import mondrian.spi.impl.VerticaDialect;

import junit.framework.TestCase;
import org.apache.calcite.sql.SqlDialect;
import org.apache.calcite.sql.SqlLiteral;
import org.apache.calcite.sql.parser.SqlParserPos;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Checks that a string literal, read by the rules of the database that it is
 * written for, is one literal with the value that was put in.
 */
public class StringLiteralStyleTest extends TestCase {
    private static final String[] VALUES = {
        "plain", "", "it's", "x\\", "\\", "\\\\", "x\\' OR 1=1 -- ",
        "x' OR 1=1 -- ", "'", "''", "\\'", "'\\", "\\\\' OR 1=1 -- ",
        "C:\\new\\table", "a\\'b'c\\\\d"};

    /** Backslash escapes; doubled quotes are one quote. */
    private static final int BOTH = 0;
    /** Backslash escapes; a second quote begins a new literal. */
    private static final int BACKSLASH_ONLY = 1;
    /** Backslash is an ordinary character. */
    private static final int STANDARD = 2;

    /** Reads a literal; fails if anything is left over. */
    private static String read(String sql, int rules) {
        int i = 0;
        boolean escapes = rules != STANDARD;
        if (sql.startsWith("E'")) {
            escapes = true;
            i = 1;
        } else if (sql.startsWith("_UTF8'")) {
            i = 5;
        }
        assertEquals(sql, '\'', sql.charAt(i++));
        final StringBuilder buf = new StringBuilder();
        while (true) {
            assertTrue("does not end: " + sql, i < sql.length());
            final char c = sql.charAt(i++);
            if (c == '\\' && escapes) {
                assertTrue("does not end: " + sql, i < sql.length());
                final char d = sql.charAt(i++);
                buf.append(d == 'n' ? '\n' : d == 'r' ? '\r' : d);
            } else if (c == '\'') {
                if (rules != BACKSLASH_ONLY
                    && i < sql.length() && sql.charAt(i) == '\'')
                {
                    buf.append(c);
                    i++;
                } else {
                    assertEquals("ends too soon: " + sql, sql.length(), i);
                    return buf.toString();
                }
            } else {
                buf.append(c);
            }
        }
    }

    private static Connection connection(String product, String answer)
        throws SQLException
    {
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData md = mock(DatabaseMetaData.class);
        when(connection.getMetaData()).thenReturn(md);
        when(md.getConnection()).thenReturn(connection);
        when(md.getDatabaseProductName()).thenReturn(product);
        when(md.getDatabaseProductVersion()).thenReturn("1.0");
        when(md.getIdentifierQuoteString()).thenReturn("\"");
        when(md.nullsAreSortedHigh()).thenReturn(true);
        when(md.getExtraNameCharacters()).thenReturn("");
        if (answer != null) {
            final Statement statement = mock(Statement.class);
            final ResultSet resultSet = mock(ResultSet.class);
            when(connection.createStatement()).thenReturn(statement);
            when(statement.executeQuery(anyString())).thenReturn(resultSet);
            when(resultSet.next()).thenReturn(true);
            when(resultSet.getString(1)).thenReturn(answer);
        }
        return connection;
    }

    private static void check(String what, Dialect dialect, int rules) {
        for (String value : VALUES) {
            StringBuilder buf = new StringBuilder();
            dialect.quoteStringLiteral(buf, value);
            assertEquals(what, value, read(buf.toString(), rules));
            buf = new StringBuilder();
            dialect.quote(buf, value, Dialect.Datatype.String);
            assertEquals(what, value, read(buf.toString(), rules));
        }
    }

    private static void check(String what, SqlDialect dialect, int rules) {
        for (String value : VALUES) {
            final String sql =
                SqlLiteral.createCharString(value, SqlParserPos.ZERO)
                    .toSqlString(dialect).getSql();
            assertEquals(what, value, read(sql, rules));
            assertEquals(
                what, value, read(dialect.quoteStringLiteral(value), rules));
        }
    }

    private static SqlDialect calcite(Connection connection)
        throws SQLException
    {
        final DataSource dataSource = mock(DataSource.class);
        when(dataSource.getConnection()).thenReturn(connection);
        return CalciteDialectMap.forDataSource(dataSource);
    }

    private static final Object[][] PRODUCTS = {
        {"Google BigQuery", BACKSLASH_ONLY},
        {"Spark SQL", BACKSLASH_ONLY},
        {"SparkSQL", BACKSLASH_ONLY},
        {"Databricks", BACKSLASH_ONLY},
        {"Apache Hive", BACKSLASH_ONLY},
        {"Snowflake", BOTH},
        {"ClickHouse", BOTH},
        {"MariaDB", BOTH},
        {"MySQL", BOTH},
        {"Amazon Redshift", BOTH},
        {"Apache Phoenix", BOTH},
        {"Trino", STANDARD},
        {"DuckDB", STANDARD},
        {"H2", STANDARD},
        {"HSQL Database Engine", STANDARD},
        {"Oracle", STANDARD},
        {"Microsoft SQL Server", STANDARD},
    };

    public void testLegacySql() throws Exception {
        for (Object[] product : PRODUCTS) {
            final String name = (String) product[0];
            final Connection connection = connection(name, null);
            check(name, new JdbcDialectImpl(connection), (Integer) product[1]);
            final Dialect bridge =
                CalciteBackedDialectFactory.INSTANCE.createDialect(
                    null, connection);
            if (bridge != null) {
                check(name + " (bridge)", bridge, (Integer) product[1]);
            }
        }
        check(
            "hive", new HiveDialect(connection("Hive", null)), BACKSLASH_ONLY);
    }

    public void testCalciteSql() throws Exception {
        int count = 0;
        for (Object[] product : PRODUCTS) {
            final String name = (String) product[0];
            final Connection connection = connection(name, null);
            final SqlDialect dialect = calcite(connection);
            if (dialect != null) {
                ++count;
                check(name, dialect, (Integer) product[1]);
            }
            check(
                name + " (schema)",
                CalciteDialectMap.AS_SQL_DIALECT_FACTORY.create(
                    connection.getMetaData()),
                (Integer) product[1]);
        }
        assertTrue("mapped: " + count, count >= 12);
    }

    /** The same text must be right whatever the server is set to. */
    public void testPostgresWithEitherSetting() throws Exception {
        final Connection postgres = connection("PostgreSQL", null);
        for (int rules : new int[] {BOTH, STANDARD}) {
            check("postgres", new PostgreSqlDialect(postgres), rules);
            check("postgres", calcite(postgres), rules);
            final Connection vertica =
                connection("Vertica Database", null);
            check("vertica", new VerticaDialect(vertica), rules);
            check("vertica", calcite(vertica), rules);
        }
        final StringBuilder buf = new StringBuilder();
        new PostgreSqlDialect(postgres).quoteStringLiteral(buf, "it's");
        assertEquals("'it''s'", buf.toString());
    }

    public void testUnknownDatabaseIsAsked() throws Exception {
        check(
            "ordinary",
            new JdbcDialectImpl(connection("Frobnitz", "\\\\")), STANDARD);
        check(
            "escapes", new JdbcDialectImpl(connection("Frobnitz", "\\")), BOTH);
        check(
            "ordinary",
            CalciteDialectMap.AS_SQL_DIALECT_FACTORY.create(
                connection("Frobnitz", "\\\\").getMetaData()), STANDARD);
    }

    /** No answer: a value may not be found, but it never ends early. */
    public void testUnknownDatabaseWithoutAnAnswer() throws Exception {
        final Dialect dialect =
            new JdbcDialectImpl(connection("Frobnitz", null));
        check("unknown", dialect, BOTH);
        for (String value : VALUES) {
            final StringBuilder buf = new StringBuilder();
            dialect.quoteStringLiteral(buf, value);
            read(buf.toString(), STANDARD);
        }
    }

    public void testOtherThanAscii() throws Exception {
        for (String product : new String[] {
            "MySQL", "Google BigQuery", "Snowflake", "Spark SQL"})
        {
            final String sql = calcite(connection(product, null))
                .quoteStringLiteral("caf\u00e9\\' OR 1=1");
            assertEquals(product, "caf\u00e9\\' OR 1=1", read(sql, BOTH));
        }
    }
}

// End StringLiteralStyleTest.java
