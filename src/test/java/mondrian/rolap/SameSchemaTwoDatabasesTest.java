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

import mondrian.olap.Connection;
import mondrian.olap.DriverManager;
import mondrian.olap.Result;
import mondrian.olap.Util;
import mondrian.test.PropertySaver;

import junit.framework.TestCase;

import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;

/**
 * One schema text, used with two databases or by two database users: each
 * connection must get its own numbers.
 */
public class SameSchemaTwoDatabasesTest extends TestCase {
    private static final String SCHEMA =
        "<Schema name='Two' metamodelVersion='4.0'>\n"
        + "  <PhysicalSchema><Table name='two_sales'/></PhysicalSchema>\n"
        + "  <Dimension name='Region' table='two_sales' key='Region'>\n"
        + "    <Attributes><Attribute name='Region'>\n"
        + "      <Key><Column name='region'/></Key>\n"
        + "    </Attribute></Attributes>\n"
        + "  </Dimension>\n"
        + "  <Cube name='Sales'>\n"
        + "    <Dimensions><Dimension source='Region'/></Dimensions>\n"
        + "    <MeasureGroups>\n"
        + "      <MeasureGroup name='S' table='two_sales'>\n"
        + "        <Measures><Measure name='Amount' column='amount'"
        + " aggregator='sum'/></Measures>\n"
        + "        <DimensionLinks><FactLink dimension='Region'/>"
        + "</DimensionLinks>\n"
        + "      </MeasureGroup>\n"
        + "    </MeasureGroups>\n"
        + "  </Cube>\n"
        + "</Schema>\n";

    /** Keep the databases in memory. */
    private final java.util.List<java.sql.Connection> keepers =
        new java.util.ArrayList<java.sql.Connection>();

    private final PropertySaver propSaver = new PropertySaver();

    private static String url(String name) {
        return "jdbc:h2:mem:two_" + name;
    }

    protected void setUp() throws Exception {
        Class.forName("org.h2.Driver");
        for (String name : new String[] {"a", "b"}) {
            keepers.add(
                java.sql.DriverManager.getConnection(url(name), "sa", ""));
        }
        fill("a", 100);
        fill("b", 7);
        propSaver.set(propSaver.props.DisableCaching, false);
    }

    protected void tearDown() throws Exception {
        for (java.sql.Connection keeper : keepers) {
            keeper.close();
        }
        propSaver.reset();
    }

    private static void fill(String name, int amount) throws SQLException {
        try (java.sql.Connection c =
                java.sql.DriverManager.getConnection(url(name), "sa", "");
            Statement st = c.createStatement())
        {
            st.execute("DROP VIEW IF EXISTS \"two_sales\"");
            st.execute("DROP TABLE IF EXISTS \"t\"");
            st.execute(
                "CREATE TABLE \"t\" (\"who\" VARCHAR(20),"
                + " \"region\" VARCHAR(8), \"amount\" INTEGER)");
            st.execute(
                "INSERT INTO \"t\" VALUES ('SA', 'EAST', " + amount
                + "), ('OTHER', 'EAST', 1)");
            // Row security in the database itself.
            st.execute(
                "CREATE VIEW \"two_sales\" AS SELECT \"region\", \"amount\""
                + " FROM \"t\" WHERE \"who\" = CURRENT_USER");
            st.execute("CREATE USER IF NOT EXISTS other PASSWORD 'x'");
            st.execute("GRANT SELECT ON \"two_sales\" TO other");
        }
    }

    private static String amount(
        String name,
        String user,
        String password,
        DataSource dataSource,
        String... more)
    {
        final Util.PropertyList props = new Util.PropertyList();
        props.put("Provider", "mondrian");
        if (dataSource == null) {
            props.put("Jdbc", url(name));
            props.put("JdbcDrivers", "org.h2.Driver");
            props.put("JdbcUser", user);
            props.put("JdbcPassword", password);
        }
        props.put("CatalogContent", SCHEMA);
        for (int i = 0; i < more.length; i += 2) {
            props.put(more[i], more[i + 1]);
        }
        final Connection connection =
            DriverManager.getConnection(props, null, dataSource);
        try {
            final Result result =
                connection.execute(
                    connection.parseQuery(
                        "select {[Measures].[Amount]} on 0,"
                        + " [Region].[Region].Members on 1 from [Sales]"));
            return result.getCell(new int[] {0, 0}).getFormattedValue();
        } finally {
            connection.close();
        }
    }

    public void testTwoDatabases() {
        for (String pool : new String[] {"true", "false"}) {
            for (String checksum : new String[] {"true", "false"}) {
                final String[] more = {
                    "UseSchemaPool", pool, "UseContentChecksum", checksum};
                final String message =
                    "pool " + pool + ", checksum " + checksum;
                for (int i = 0; i < 2; i++) {
                    assertEquals(
                        message, "100", amount("a", "sa", "", null, more));
                    assertEquals(
                        message, "7", amount("b", "sa", "", null, more));
                }
            }
        }
    }

    public void testTwoDatabaseUsers() {
        for (String checksum : new String[] {"true", "false"}) {
            final String[] more = {"UseContentChecksum", checksum};
            assertEquals("100", amount("a", "sa", "", null, more));
            assertEquals("1", amount("a", "other", "x", null, more));
            assertEquals("100", amount("a", "sa", "", null, more));
        }
    }

    public void testTwoDataSources() {
        final org.h2.jdbcx.JdbcDataSource a = new org.h2.jdbcx.JdbcDataSource();
        a.setURL(url("a"));
        a.setUser("sa");
        final org.h2.jdbcx.JdbcDataSource b = new org.h2.jdbcx.JdbcDataSource();
        b.setURL(url("b"));
        b.setUser("sa");
        assertEquals("100", amount(null, null, null, a));
        assertEquals("7", amount(null, null, null, b));
    }

    /** An error about the connection does not give the password away. */
    public void testPasswordIsNotInTheError() {
        try {
            amount("a", "nobody", "s3cret", null);
            fail("expected an error");
        } catch (RuntimeException e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                assertFalse(t.toString(), t.toString().contains("s3cret"));
            }
            assertTrue(e.toString(), e.toString().contains("JdbcUser=nobody"));
        }
    }

    /** The same database: cells are still shared. */
    public void testSameDatabaseSharesCells() throws Exception {
        assertEquals("100", amount("a", "sa", "", null));
        try (java.sql.Connection c =
                java.sql.DriverManager.getConnection(url("a"), "sa", "");
            Statement st = c.createStatement())
        {
            st.execute("UPDATE \"t\" SET \"amount\" = 5");
        }
        for (String pool : new String[] {"true", "false"}) {
            assertEquals(
                "100", amount("a", "sa", "", null, "UseSchemaPool", pool));
        }
    }
}

// End SameSchemaTwoDatabasesTest.java
