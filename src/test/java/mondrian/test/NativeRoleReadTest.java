/*
* This software is subject to the terms of the Eclipse Public License v1.0
* Agreement, available at the following URL:
* http://www.eclipse.org/legal/epl-v10.html.
* You must accept the terms of that agreement to use this software.
*
* Copyright (c) 2027 Spicule LTD
* All Rights Reserved.
*/
package mondrian.test;

import mondrian.olap.Result;

/**
 * A set that is read with SQL must be the same as when it is computed in
 * memory, if a role sees part of the facts.
 */
public class NativeRoleReadTest extends FoodMartTestCase {
    private TestContext context(String rollup, String grants) {
        return getTestContext().create(
            null, null, null, null, null,
            "<Role name='R'><SchemaGrant access='none'>"
            + "<CubeGrant cube='Sales' access='all'>"
            + "<HierarchyGrant hierarchy='[Store].[Stores]' access='custom'"
            + " rollupPolicy='" + rollup + "'>" + grants
            + "</HierarchyGrant></CubeGrant></SchemaGrant></Role>")
            .withRole("R");
    }

    private static final String ONE_STORE =
        "<MemberGrant member='[Store].[Stores].[USA].[WA].[Bellingham]'"
        + " access='all'/>";

    /** Every tuple must have a number that the role can see. */
    private void check(TestContext context, int expected) {
        final Result result =
            context.executeQuery(
                "select {[Measures].[Unit Sales]} on 0,"
                + " NonEmptyCrossJoin([Customer].[Customers].[City].Members,"
                + " [Product].[Products].[Product Department].Members) on 1"
                + " from [Sales]");
        final int count = result.getAxes()[1].getPositions().size();
        int empty = 0;
        for (int i = 0; i < count; i++) {
            if (result.getCell(new int[] {0, i}).isNull()) {
                ++empty;
            }
        }
        assertEquals("tuples without visible facts, of " + count, 0, empty);
        assertEquals(expected, count);
    }

    public void testNonEmptyCrossJoinPartial() {
        check(context("partial", ONE_STORE), 67);
    }

    /** Totals are complete, so the tuples are too. */
    public void testNonEmptyCrossJoinFull() {
        check(context("full", ONE_STORE), 1706);
    }

    /** The list of visible members is longer than the limit of a list. */
    public void testNonEmptyCrossJoinWithLimitOfList() {
        propSaver.set(propSaver.props.MaxConstraints, 1);
        check(context("partial", ONE_STORE), 67);
    }

    /** The number of members of a level is not shared between roles. */
    public void testLevelCardinality() {
        final TestContext all = TestContext.instance().withFreshConnection();
        final int total;
        try {
            total = cardinality(all);
            assertTrue("total " + total, total > 1);
            assertEquals(1, cardinality(context("full", ONE_STORE)));
            assertEquals(total, cardinality(all));
        } finally {
            all.close();
        }
        // The other way round, in a schema that nobody has used yet.
        final TestContext context = context("full", ONE_STORE);
        assertEquals(1, cardinality(context));
        assertEquals(total, cardinality(context.withRole(null)));
        assertEquals(1, cardinality(context));
    }

    private static int cardinality(TestContext context) {
        final mondrian.olap.SchemaReader reader =
            context.getConnection().getSchema().lookupCube("Sales", true)
                .getSchemaReader(context.getConnection().getRole())
                .withLocus();
        for (mondrian.olap.Dimension dimension
            : reader.getCube().getDimensionList())
        {
            if (dimension.getName().equals("Store")) {
                return reader.getLevelCardinality(
                    dimension.getHierarchyList().get(0).getLevelList().get(3),
                    true, true);
            }
        }
        throw new AssertionError();
    }

    public void testChildrenCardinality() {
        final TestContext context = context("partial", ONE_STORE);
        final String result =
            TestContext.toString(
                context.executeQuery(
                    "with member [Measures].[N] as '[Store].[Stores].[USA]"
                    + ".[WA].Properties(\"CHILDREN_CARDINALITY\")'"
                    + " select [Measures].[N] on 0 from [Sales]"));
        assertTrue(result, result.contains("Row #0: 1\n"));
    }
}

// End NativeRoleReadTest.java
