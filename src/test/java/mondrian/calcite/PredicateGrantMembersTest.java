/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2027 Spicule LTD
* All Rights Reserved.
*/
package mondrian.calcite;

import mondrian.olap.Connection;
import mondrian.olap.DriverManager;
import mondrian.olap.Result;
import mondrian.olap.Util;
import mondrian.test.TestContext;

import junit.framework.TestCase;

import java.sql.Statement;

/**
 * A predicate grant limits the members that are read from the secured fact
 * table, and not only the numbers.
 */
public class PredicateGrantMembersTest extends TestCase {
    private static final String URL =
        "jdbc:h2:mem:pg_members;DB_CLOSE_DELAY=-1";

    private static final String[] DDL = {
        "DROP TABLE IF EXISTS \"inv\"",
        "DROP TABLE IF EXISTS \"product\"",
        "CREATE TABLE \"inv\" (\"tenant\" VARCHAR(20), \"year\" INTEGER,"
        + " \"no\" INTEGER, \"customer\" VARCHAR(20), \"pid\" INTEGER,"
        + " \"amount\" INTEGER)",
        "INSERT INTO \"inv\" VALUES ('a', 2025, 1, 'Anna', 1, 10),"
        + " ('a', 2026, 2, 'Aldo', 1, 20), ('b', 2026, 3, 'Bert', 2, 300),"
        + " ('b', 2027, 4, 'Bob', 2, 400), ('c', 2026, 5, NULL, 1, 5)",
        "CREATE TABLE \"product\" (\"pid\" INTEGER, \"pname\" VARCHAR(20))",
        "INSERT INTO \"product\" VALUES (1, 'Pen'), (2, 'Ink')"};

    private static String measureGroup(String name) {
        return "<MeasureGroup name='" + name + "' table='inv'><Measures>"
            + "<Measure name='" + name + " Amount' column='amount'"
            + " aggregator='sum'/></Measures><DimensionLinks>"
            + "<FactLink dimension='Invoice'/>"
            + "<ForeignKeyLink dimension='Product'"
            + " foreignKeyColumn='pid'/></DimensionLinks></MeasureGroup>";
    }

    private static final String SCHEMA =
        "<Schema name='PGM' metamodelVersion='4.0'>\n"
        + "  <PhysicalSchema><Table name='inv'/>"
        + "<Table name='product' keyColumn='pid'/></PhysicalSchema>\n"
        + "  <QueryParameter name='tenant' type='String'"
        + " defaultValue='a'/>\n"
        + "  <Cube name='Sales'>\n"
        + "    <Dimensions>\n"
        + "      <Dimension name='Invoice' table='inv' key='No'>\n"
        + "        <Attributes>\n"
        + "          <Attribute name='Year' keyColumn='year'/>\n"
        + "          <Attribute name='No' keyColumn='no'>\n"
        + "            <Property attribute='Customer'/>\n"
        + "          </Attribute>\n"
        + "          <Attribute name='Customer' keyColumn='customer'/>\n"
        + "        </Attributes>\n"
        + "        <Hierarchies>\n"
        + "          <Hierarchy name='Invoices' allMemberName='All'>"
        + "<Level attribute='Year'/><Level attribute='No'/></Hierarchy>\n"
        + "        </Hierarchies>\n"
        + "      </Dimension>\n"
        + "      <Dimension name='Product' table='product' key='Id'>\n"
        + "        <Attributes><Attribute name='Id' keyColumn='pid'"
        + " nameColumn='pname'/></Attributes>\n"
        + "      </Dimension>\n"
        + "    </Dimensions>\n"
        + "    <MeasureGroups>" + measureGroup("S") + "</MeasureGroups>\n"
        + "  </Cube>\n"
        + "  <Role name='Tenant'><SchemaGrant access='all'>"
        + "<CubeGrant cube='Sales' access='all'><PredicateGrant"
        + " measureGroup='S' column='tenant' operator='eq'"
        + " parameter='tenant'/></CubeGrant></SchemaGrant></Role>\n"
        + "  <Role name='Open'><SchemaGrant access='all'/></Role>\n"
        + "</Schema>\n";

    protected void setUp() throws Exception {
        Class.forName("org.h2.Driver");
        try (java.sql.Connection c =
                java.sql.DriverManager.getConnection(URL, "sa", "");
            Statement st = c.createStatement())
        {
            for (String sql : DDL) {
                st.execute(sql);
            }
        }
    }

    private static Connection connect(String role, String tenant) {
        final Util.PropertyList props = new Util.PropertyList();
        props.put("Provider", "mondrian");
        props.put("Jdbc", URL);
        props.put("JdbcDrivers", "org.h2.Driver");
        props.put("JdbcUser", "sa");
        props.put("JdbcPassword", "");
        props.put("CatalogContent", SCHEMA);
        props.put("Role", role);
        if (tenant != null) {
            props.put("session.tenant", tenant);
        }
        return DriverManager.getConnection(props, null);
    }

    private static String run(String role, String tenant, String mdx) {
        final Connection connection = connect(role, tenant);
        try {
            final Result result =
                connection.execute(connection.parseQuery(mdx));
            return TestContext.toString(result);
        } finally {
            connection.close();
        }
    }

    private static void check(
        String result,
        String[] visible,
        String[] hidden)
    {
        for (String s : visible) {
            assertTrue(s + " is missing: " + result, result.contains(s));
        }
        for (String s : hidden) {
            assertFalse(s + " is shown: " + result, result.contains(s));
        }
    }

    private static final String[] A = {"[1]", "[2]"};
    private static final String[] B = {"[3]", "[4]"};

    public void testLevelMembers() {
        final String mdx =
            "select [Invoice].[Invoices].[No].Members on 0 from [Sales]";
        // The open role first, so that all members are in the cache.
        check(
            run("Open", null, mdx),
            new String[] {"[1]", "[2]", "[3]", "[4]", "[5]"},
            new String[] {});
        check(run("Tenant", "a", mdx), A, new String[] {"[3]", "[4]", "[5]"});
        check(run("Tenant", "b", mdx), B, new String[] {"[1]", "[2]", "[5]"});
        check(
            run("Tenant", "nobody", mdx), new String[] {},
            new String[] {"[1]", "[2]", "[3]", "[4]", "[5]"});
        check(
            run("Tenant", "a' or '1'='1", mdx), new String[] {},
            new String[] {"[1]", "[2]", "[3]", "[4]", "[5]"});
    }

    public void testOtherWaysToListMembers() {
        final String[] hidden = {"[3]", "[4]", "[5]", "2027", "Bert", "Bob"};
        for (String set : new String[] {
            "[Invoice].[Invoices].Members",
            "Descendants([Invoice].[Invoices].[All])",
            "Hierarchize(Union([Invoice].[Invoices].[All].Children,"
            + " [Invoice].[Invoices].[All].Children.Item(1).Children))",
            "[Invoice].[Invoices].[2026].Children",
            "{[Invoice].[Invoices].[2025].[1] : NULL}",
            "{[Invoice].[Invoices].[2026].[2],"
            + " [Invoice].[Invoices].[2026].[2].NextMember,"
            + " [Invoice].[Invoices].[2026].[2].Lead(2)}",
            "[Invoice].[Customer].[Customer].Members"})
        {
            final String mdx = "select " + set + " on 0 from [Sales]";
            final String result;
            try {
                result = run("Tenant", "a", mdx);
            } catch (RuntimeException e) {
                throw new RuntimeException(set, e);
            }
            check(result, new String[] {}, hidden);
        }
        check(
            run(
                "Tenant", "a",
                "select [Invoice].[Customer].[Customer].Members on 0"
                + " from [Sales]"),
            new String[] {"Anna", "Aldo"}, hidden);
    }

    public void testHiddenMemberCannotBeNamed() {
        for (String member : new String[] {
            "[Invoice].[Invoices].[2026].[3]",
            "[Invoice].[Invoices].[No].&[3]",
            "[Invoice].[Invoices].[2027]",
            "[Invoice].[Customer].[Bert]"})
        {
            try {
                final String result =
                    run(
                        "Tenant", "a",
                        "select {" + member + "} on 0 from [Sales]");
                fail(member + ": " + result);
            } catch (RuntimeException e) {
                Throwable cause = e;
                while (cause.getCause() != null) {
                    cause = cause.getCause();
                }
                assertTrue(
                    cause.toString(), cause.toString().contains("not found"));
            }
        }
    }

    public void testCounts() {
        for (String expression : new String[] {
            "[Invoice].[Invoices].[No].Members.Count",
            "[Invoice].[Invoices].[All].Children.Count",
            "[Invoice].[Invoices].[All].Properties(\"CHILDREN_CARDINALITY\")"})
        {
            final String result =
                run(
                    "Tenant", "a",
                    "with member [Measures].[X] as '" + expression + "'"
                    + " select [Measures].[X] on 0 from [Sales]");
            assertTrue(
                expression + ": " + result, result.contains("Row #0: 2\n"));
        }
    }

    /** Members of another table are shared, and stay as they are. */
    public void testSharedDimension() {
        check(
            run(
                "Tenant", "a",
                "select [Product].[Id].Members on 0 from [Sales]"),
            new String[] {"[Pen]", "[Ink]"}, new String[] {});
    }

    public void testNumbersAreTheTenantsOwn() {
        final String mdx =
            "select [Invoice].[Invoices].[All] on 0 from [Sales]";
        assertTrue(run("Tenant", "a", mdx).contains("Row #0: 30\n"));
        assertTrue(run("Tenant", "b", mdx).contains("Row #0: 700\n"));
        assertTrue(run("Open", null, mdx).contains("Row #0: 735\n"));
    }

    /**
     * The default of the parameter is for queries. It does not make an unknown
     * user tenant 'a'.
     */
    public void testNoValueIsNotTheDefault() {
        for (String mdx : new String[] {
            "select [Measures].[S Amount] on 0 from [Sales]",
            "select [Invoice].[Invoices].[No].Members on 0 from [Sales]",
            "select [Product].[Id].Members on 0 from [Sales]"})
        {
            final String result;
            try {
                result = run("Tenant", null, mdx);
            } catch (RuntimeException e) {
                continue;
            }
            check(result, new String[] {}, new String[] {"[1]", "30", "20"});
        }
    }
}

// End PredicateGrantMembersTest.java
