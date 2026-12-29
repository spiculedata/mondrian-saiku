/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2026 Spicule
// All Rights Reserved.
*/
package mondrian.rolap.agg;

import mondrian.olap.MondrianProperties;
import mondrian.olap.Result;
import mondrian.rolap.RolapUtil;
import mondrian.test.FoodMartTestCase;
import mondrian.test.TestContext;

import java.util.concurrent.*;

/**
 * A query must not fail because another user's segment is still loading.
 *
 * <p>Two users start on a cold cache. The first asks for quarters, so a
 * year-and-quarter segment starts loading. The second asks for the year
 * total. The segment index offers the first user's segment as something to
 * roll the year up from, but its body is not there yet. Before the fix the
 * second query skipped that rollup without asking for the data any other
 * way, went round again, was offered the same unfinished segment, and gave
 * up with "Query required more than 12 iterations" (or "Failed to load all
 * aggregations after 10 passes" when the cells sat under NON EMPTY).</p>
 */
public class InFlightRollupCandidateTest extends FoodMartTestCase {

    private static final long TIMEOUT_SECONDS = 60;

    private static final String QUARTERS_QUERY =
        "select {[Measures].[Unit Sales]} on 0,\n"
        + " {[Time].[Time].[1997].Children} on 1\n"
        + "from [Sales]";

    private static final String YEAR_QUERY =
        "select {[Measures].[Unit Sales]} on 0,\n"
        + " {[Time].[Time].[1997]} on 1\n"
        + "from [Sales]";

    private static final String NON_EMPTY_YEAR_QUERY =
        "select NON EMPTY {[Measures].[Unit Sales]} on 0,\n"
        + " NON EMPTY TopCount({[Time].[Time].[1997]}, 1,"
        + " [Measures].[Unit Sales]) on 1\n"
        + "from [Sales]";

    @Override
    protected void setUp() throws Exception {
        super.setUp();
        propSaver.set(
            MondrianProperties.instance().EnableInMemoryRollup, true);
        propSaver.set(MondrianProperties.instance().DisableCaching, false);
        propSaver.set(MondrianProperties.instance().UseAggregates, false);
        propSaver.set(MondrianProperties.instance().ReadAggregates, false);
    }

    @Override
    protected void tearDown() throws Exception {
        RolapUtil.setHook(null);
        super.tearDown();
    }

    public void testYearTotalWhileQuarterSegmentIsLoading() throws Exception {
        assertSecondQueryAnswersWhileFirstIsLoading(YEAR_QUERY);
    }

    public void testNonEmptyYearTotalWhileQuarterSegmentIsLoading()
        throws Exception
    {
        assertSecondQueryAnswersWhileFirstIsLoading(NON_EMPTY_YEAR_QUERY);
    }

    private void assertSecondQueryAnswersWhileFirstIsLoading(String second)
        throws Exception
    {
        // The answers each query gives on its own, cache flushed first.
        getTestContext().flushSchemaCache();
        final String quartersExpected = TestContext.toString(
            getTestContext().withFreshConnection()
                .executeQuery(QUARTERS_QUERY));
        getTestContext().flushSchemaCache();
        final String secondExpected = TestContext.toString(
            getTestContext().withFreshConnection().executeQuery(second));

        getTestContext().flushSchemaCache();
        final TestContext context = getTestContext().withFreshConnection();

        final CountDownLatch quarterLoadStarted = new CountDownLatch(1);
        final CountDownLatch releaseQuarterLoad = new CountDownLatch(1);
        RolapUtil.setHook(
            new RolapUtil.ExecuteQueryHook() {
                public void onExecuteQuery(String sql) {
                    if (!isQuarterSegmentLoad(sql)) {
                        return;
                    }
                    quarterLoadStarted.countDown();
                    try {
                        releaseQuarterLoad.await(
                            TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
            });

        final ExecutorService executor = Executors.newSingleThreadExecutor();
        final Future<Result> quarters = executor.submit(
            new Callable<Result>() {
                public Result call() {
                    return context.executeQuery(QUARTERS_QUERY);
                }
            });
        try {
            assertTrue(
                "the quarter segment load never started",
                quarterLoadStarted.await(TIMEOUT_SECONDS, TimeUnit.SECONDS));

            final String secondActual;
            try {
                secondActual =
                    TestContext.toString(context.executeQuery(second));
            } finally {
                releaseQuarterLoad.countDown();
            }
            assertEquals(secondExpected, secondActual);
            assertEquals(
                quartersExpected,
                TestContext.toString(
                    quarters.get(TIMEOUT_SECONDS, TimeUnit.SECONDS)));
        } finally {
            releaseQuarterLoad.countDown();
            // Let the first query finish even when an assertion failed, so
            // it does not run on into the next test's cache flush.
            try {
                quarters.get(TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                // Already reported, or the assertions above will say why.
            }
            executor.shutdownNow();
        }
    }

    private static boolean isQuarterSegmentLoad(String sql) {
        final String lower = sql.toLowerCase();
        return lower.contains("unit_sales") && lower.contains("quarter");
    }
}
