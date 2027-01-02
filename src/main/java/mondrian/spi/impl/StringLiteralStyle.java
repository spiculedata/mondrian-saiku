/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2027 Spicule LTD
* All Rights Reserved.
*/
package mondrian.spi.impl;

import mondrian.olap.Util;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Locale;

/**
 * How a database reads a string literal, and so how to write one. Used for the
 * SQL that Mondrian writes itself and for the SQL that Calcite writes.
 */
public enum StringLiteralStyle {
    /** A backslash is an ordinary character; a quote is doubled. */
    STANDARD {
        public void quote(StringBuilder buf, String value) {
            Util.singleQuoteString(value, buf);
        }
    },

    /**
     * A backslash is an ordinary character or not, depending on a setting of
     * the server ({@code standard_conforming_strings}). The form
     * {@code E'...'} means the same with either.
     */
    POSTGRES {
        public void quote(StringBuilder buf, String value) {
            if (value.indexOf('\\') >= 0) {
                buf.append('E');
            }
            DOUBLED.quote(buf, value);
        }
    },

    /**
     * A backslash escapes the next character, and a quote can be doubled. In a
     * database where the backslash is ordinary after all, a value with a
     * backslash is not found, but the literal still ends where it should: that
     * makes this the style for a database that we do not know.
     */
    DOUBLED {
        public void quote(StringBuilder buf, String value) {
            Util.singleQuoteString(Util.replace(value, "\\", "\\\\"), buf);
        }
    },

    /**
     * A backslash escapes the next character, and two adjacent quotes end one
     * literal and begin another.
     */
    BACKSLASH {
        public void quote(StringBuilder buf, String value) {
            buf.append('\'');
            for (int i = 0; i < value.length(); i++) {
                final char c = value.charAt(i);
                switch (c) {
                case '\\':
                case '\'':
                    buf.append('\\').append(c);
                    break;
                case '\n':
                    buf.append("\\n");
                    break;
                case '\r':
                    buf.append("\\r");
                    break;
                default:
                    buf.append(c);
                }
            }
            buf.append('\'');
        }
    };

    private static final String[] BACKSLASH_PRODUCTS = {
        "bigquery", "spark", "databricks", "hive", "impala"};

    private static final String[] DOUBLED_PRODUCTS = {
        "mysql", "mariadb", "infobright", "singlestore", "memsql", "tidb",
        "doris", "starrocks", "redshift", "monetdb", "snowflake", "clickhouse",
        "databend", "phoenix"};

    private static final String[] POSTGRES_PRODUCTS = {
        "postgre", "greenplum", "enterprisedb", "cockroach", "yugabyte",
        "vertica"};

    private static final String[] STANDARD_PRODUCTS = {
        "oracle", "sql server", "db2", "hsql", "derby", "duckdb", "trino",
        "presto", "athena", "exasol", "luciddb", "optiq", "calcite",
        "teradata", "firebird", "interbase", "informix", "ingres", "sybase",
        "adaptive server", "access", "nuodb", "vectorwise", "neoview",
        "sqlstream", "sqlite"};

    /** Appends {@code value} as a string literal. */
    public abstract void quote(StringBuilder buf, String value);

    /**
     * Returns the style of a database.
     *
     * @param productName Name of the product, according to its driver
     * @param connection Connection to ask if the product is not a known one,
     *   or null
     */
    public static StringLiteralStyle of(
        String productName,
        Connection connection)
    {
        final String p =
            productName == null ? "" : productName.toLowerCase(Locale.ROOT);
        if (p.equals("h2") || containsAny(p, STANDARD_PRODUCTS)) {
            return STANDARD;
        } else if (containsAny(p, BACKSLASH_PRODUCTS)) {
            return BACKSLASH;
        } else if (containsAny(p, DOUBLED_PRODUCTS)) {
            return DOUBLED;
        } else if (containsAny(p, POSTGRES_PRODUCTS)) {
            return POSTGRES;
        }
        return ask(connection);
    }

    private static boolean containsAny(String s, String[] parts) {
        for (String part : parts) {
            if (s.contains(part)) {
                return true;
            }
        }
        return false;
    }

    private static StringLiteralStyle ask(Connection connection) {
        if (connection != null) {
            try (Statement statement = connection.createStatement();
                ResultSet resultSet = statement.executeQuery("select '\\\\'"))
            {
                if (resultSet.next()
                    && "\\\\".equals(resultSet.getString(1)))
                {
                    return STANDARD;
                }
            } catch (Exception e) {
                // Cannot say. Use the style that is safe with either.
                Util.discard(e);
            }
        }
        return DOUBLED;
    }
}

// End StringLiteralStyle.java
