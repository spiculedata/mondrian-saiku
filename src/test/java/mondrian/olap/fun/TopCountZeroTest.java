/*
 *   Copyright 2026 Spicule Ltd
 *   Eclipse Public License v1.0.
 */
package mondrian.olap.fun;

import mondrian.test.FoodMartTestCase;

/**
 * #141: {@code TopCount(S, 0, M)} means "the top nothing" and must return
 * the empty set, whether or not the native (SQL) evaluator takes the call.
 * The native path returned every member with fact rows, because
 * {@link TopBottomCountFunDef} handed the call to the native evaluator
 * before reaching its own zero guard.
 */
public class TopCountZeroTest extends FoodMartTestCase {

    private static final String EMPTY_COLUMNS =
        "Axis #0:\n"
        + "{}\n"
        + "Axis #1:\n";

    private void setNative(boolean enabled) {
        propSaver.set(propSaver.props.EnableNativeTopCount, enabled);
        propSaver.set(propSaver.props.EnableNativeNonEmpty, enabled);
        propSaver.set(propSaver.props.EnableNativeCrossJoin, enabled);
        propSaver.set(propSaver.props.EnableNativeFilter, enabled);
    }

    private void assertTopCountZeroIsEmpty(String set) {
        assertTopCountIsEmpty(set, "0");
    }

    private void assertTopCountIsEmpty(String set, String count) {
        final String mdx =
            "SELECT TopCount(" + set + ", " + count
            + ", [Measures].[Unit Sales])"
            + " ON COLUMNS FROM [Sales]";
        setNative(true);
        assertQueryReturns(mdx, EMPTY_COLUMNS);
        setNative(false);
        assertQueryReturns(mdx, EMPTY_COLUMNS);
    }

    public void testStoreCountry() {
        assertTopCountZeroIsEmpty("[Store].[Stores].[Store Country].Members");
    }

    public void testTimeYear() {
        assertTopCountZeroIsEmpty("[Time].[Time].[Year].Members");
    }

    public void testStoreType() {
        assertTopCountZeroIsEmpty("[Store].[Store Type].[Store Type].Members");
    }

    public void testCountFromAnExpression() {
        // Not a literal, so the native evaluator declines it and this runs
        // in memory; it guards that path rather than #141 itself.
        assertTopCountIsEmpty(
            "[Store].[Stores].[Store Country].Members", "3 - 3");
    }

    public void testNullCount() {
        assertTopCountIsEmpty(
            "[Store].[Stores].[Store Country].Members", "NULL");
    }

    public void testZeroWithoutOrderingMeasure() {
        assertBothPathsReturnEmpty(
            "SELECT TopCount([Store].[Stores].[Store Country].Members, 0)"
            + " ON COLUMNS FROM [Sales]");
    }

    public void testBottomCountZero() {
        assertBothPathsReturnEmpty(
            "SELECT BottomCount([Store].[Stores].[Store Country].Members, 0,"
            + " [Measures].[Unit Sales]) ON COLUMNS FROM [Sales]");
    }

    private void assertBothPathsReturnEmpty(String mdx) {
        setNative(true);
        assertQueryReturns(mdx, EMPTY_COLUMNS);
        setNative(false);
        assertQueryReturns(mdx, EMPTY_COLUMNS);
    }

    public void testNonZeroCountIsUnchanged() {
        final String mdx =
            "SELECT TopCount([Store].[Stores].[Store Country].Members, 1,"
            + " [Measures].[Unit Sales]) ON COLUMNS FROM [Sales]";
        final String expected =
            "Axis #0:\n"
            + "{}\n"
            + "Axis #1:\n"
            + "{[Store].[Stores].[USA]}\n"
            + "Row #0: 266,773\n";
        setNative(true);
        assertQueryReturns(mdx, expected);
        setNative(false);
        assertQueryReturns(mdx, expected);
    }
}
