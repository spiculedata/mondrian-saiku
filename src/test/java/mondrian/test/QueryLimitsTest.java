/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
*/
package mondrian.test;

import mondrian.olap.*;
import mondrian.olap.fun.vba.Vba;
import mondrian.olap.type.*;
import mondrian.server.Execution;
import mondrian.spi.UserDefinedFunction;
import mondrian.util.Format;

import java.lang.reflect.Field;
import java.util.Collections;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.*;

/**
 * Tests that one query cannot keep a thread or the memory for itself.
 */
public class QueryLimitsTest extends FoodMartTestCase {
    private static final String MATCHES_TIMEOUT =
        "mondrian.olap.fun.matchesTimeout";

    /** Thread that evaluated {@link WaitUdf} or {@link MarkUdf}. */
    private static volatile Thread worker;

    /** Runs something that might never end. */
    private static <T> T limited(Callable<T> callable) throws Exception {
        final FutureTask<T> task = new FutureTask<T>(callable);
        final Thread thread = new Thread(task, "QueryLimitsTest");
        thread.setDaemon(true);
        thread.start();
        try {
            return task.get(20, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof Exception) {
                throw (Exception) e.getCause();
            }
            throw (Error) e.getCause();
        } catch (TimeoutException e) {
            throw new AssertionError("does not end");
        }
    }

    private static String message(Throwable e) {
        final StringBuilder buf = new StringBuilder();
        for (; e != null; e = e.getCause()) {
            buf.append(e).append('\n');
        }
        return buf.toString();
    }

    private static void assertFails(String expected, Callable<?> callable) {
        Object result;
        try {
            result = limited(callable);
        } catch (Throwable e) {
            final String message = message(e);
            assertTrue(message, message.contains(expected));
            assertFalse(message, message.contains("StackOverflowError"));
            return;
        }
        fail("expected '" + expected + "', got a result: " + result);
    }

    private Callable<Object> query(final String mdx) {
        final TestContext context = getTestContext();
        return new Callable<Object>() {
            public Object call() {
                return TestContext.toString(context.executeQuery(mdx));
            }
        };
    }

    private static String measure(String exp) {
        return "with member [Measures].[X] as " + exp
            + " select [Measures].[X] on 0 from [Sales]";
    }

    private static String repeat(String s, int count) {
        return String.join("", Collections.nCopies(count, s));
    }

    // Functions

    public void testMatchesEnds() {
        final MondrianProperties properties = MondrianProperties.instance();
        properties.setProperty(MATCHES_TIMEOUT, "500");
        try {
            assertFails(
                "took longer than 500 milliseconds",
                query(
                    measure(
                        "IIF(\"" + repeat("a", 60)
                        + "!\" MATCHES \"(a+)+\\1b\", 1, 2)")));
        } finally {
            properties.remove(MATCHES_TIMEOUT);
        }
    }

    public void testMatchesObeysQueryTimeout() {
        propSaver.set(propSaver.props.QueryTimeout, 1);
        assertFails(
            "Query timeout of 1 seconds reached",
            query(
                measure(
                    "IIF(\"" + repeat("a", 60)
                    + "!\" MATCHES \"(a+)+\\1b\", 1, 2)")));
        assertWorkerStops(findWorker("MatchesUdf"));
    }

    public void testMatchesWithDeepRecursion() {
        final String s = repeat("ab", 50000);
        try {
            query(measure("IIF(\"" + s + "\" MATCHES \"(a|b)*\", 1, 2)"))
                .call();
        } catch (Exception e) {
            fail(message(e));
        } catch (StackOverflowError e) {
            fail("StackOverflowError");
        }
    }

    public void testMatchesStillMatches() {
        assertExprReturns("IIF(\"Foodmart\" MATCHES \"F.*t\", 1, 2)", "1");
        assertExprReturns("IIF(\"Foodmart\" MATCHES \"F.*x\", 1, 2)", "2");
        assertExprReturns("IIF(\"Foodmart\" MATCHES \"Food\", 1, 2)", "2");
    }

    public void testReplace() {
        assertFails(
            "Find parameter of Replace function must not be empty",
            new Callable<Object>() {
                public Object call() {
                    return Vba.replace("a", "", "");
                }
            });
        final String thousand = repeat("a", 10000);
        assertFails(
            "Result of Replace function would be longer than",
            new Callable<Object>() {
                public Object call() {
                    return Vba.replace(thousand, "a", thousand).length();
                }
            });
        assertEquals("xbcxbc", Vba.replace("abcabc", "a", "x"));
        assertEquals("aaaa", Vba.replace("aa", "a", "aa"));
        assertEquals("abcxbc", Vba.replace("abcabc", "a", "x", 2));
        assertEquals("xbcabc", Vba.replace("abcabc", "a", "x", 1, 1));
        assertEquals("abcabc", Vba.replace("abcabc", "a", "x", 1, 0));
        assertEquals("bcbc", Vba.replace("abcabc", "a", ""));
    }

    public void testLongStrings() {
        for (final int length : new int[] {1000001, Integer.MAX_VALUE}) {
            assertFails(
                "Result of Space function would be longer than",
                new Callable<Object>() {
                    public Object call() {
                        return Vba.space(length).length();
                    }
                });
            assertFails(
                "Result of String function would be longer than",
                new Callable<Object>() {
                    public Object call() {
                        return Vba.string(length, 'x').length();
                    }
                });
        }
        assertFails(
            "must be non-negative",
            new Callable<Object>() {
                public Object call() {
                    return Vba.space(-1);
                }
            });
        assertEquals("   ", Vba.space(3));
        assertEquals("xxx", Vba.string(3, 'x'));
        assertEquals("", Vba.string(0, 'x'));
    }

    // Time limit

    /** A thread that did not notice the timeout first must stop as well. */
    public void testTimeoutStopsEachThread() throws Exception {
        final Execution execution =
            new Execution(
                ((mondrian.rolap.RolapConnection) getConnection())
                    .getInternalStatement(),
                1);
        execution.start();
        Thread.sleep(20);
        for (int i = 0; i < 3; i++) {
            try {
                execution.checkCancelOrTimeout();
                fail("check " + i + " passed");
            } catch (QueryTimeoutException e) {
                // ok
            }
        }
    }

    public void testFunctionThatWaitsIsStopped() {
        final TestContext context = udf(WaitUdf.class);
        worker = null;
        propSaver.set(propSaver.props.QueryTimeout, 1);
        assertFails(
            "Query timeout of 1 seconds reached",
            new Callable<Object>() {
                public Object call() {
                    return context.executeQuery(
                        measure("WaitUdf([Measures].[Unit Sales])"));
                }
            });
        assertWorkerStops(worker);
    }

    /** Lots of tuples and no cells. */
    public void testLoopOverTuplesIsStopped() {
        checkLoop(
            "Count(CrossJoin(CrossJoin([Customer].[Customers].[Name].Members,"
            + " [Product].[Products].[Product Name].Members),"
            + " [Store].[Stores].Members))");
    }

    /** Lots of cheap calculations. */
    public void testLoopOverCalculationsIsStopped() {
        checkLoop(
            "Sum([Customer].[Customers].[Name].Members,"
            + " Sum([Product].[Products].[Product Name].Members,"
            + " Sum([Store].[Stores].[Store Name].Members,"
            + " [Customer].[Customers].CurrentMember.Level.Ordinal"
            + " + [Product].[Products].CurrentMember.Level.Ordinal"
            + " + [Store].[Stores].CurrentMember.Level.Ordinal)))");
    }

    private void checkLoop(String exp) {
        final TestContext context = udf(MarkUdf.class);
        worker = null;
        propSaver.set(propSaver.props.QueryTimeout, 2);
        assertFails(
            "Query timeout of 2 seconds reached",
            new Callable<Object>() {
                public Object call() {
                    return TestContext.toString(
                        context.executeQuery(
                            measure("WaitUdf(0) + " + exp)));
                }
            });
        assertWorkerStops(worker);
    }

    private TestContext udf(Class<?> clazz) {
        return TestContext.instance().create(
            null, null, null, null,
            "<UserDefinedFunction name='WaitUdf' className='"
            + clazz.getName() + "'/>",
            null);
    }

    private static Thread findWorker(String className) {
        for (Map.Entry<Thread, StackTraceElement[]> entry
            : Thread.getAllStackTraces().entrySet())
        {
            for (StackTraceElement element : entry.getValue()) {
                if (element.getClassName().contains(className)) {
                    return entry.getKey();
                }
            }
        }
        return null;
    }

    private static boolean isBusy(Thread thread) {
        for (StackTraceElement element : thread.getStackTrace()) {
            if (element.getClassName().equals("mondrian.rolap.RolapResult")) {
                return true;
            }
        }
        return false;
    }

    private static void assertWorkerStops(Thread thread) {
        if (thread == null) {
            return;
        }
        for (int i = 0; i < 100; i++) {
            if (!isBusy(thread)) {
                return;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
        fail("the thread goes on after the timeout");
    }

    // Memory

    public void testFormatMapIsLimited() throws Exception {
        for (int i = 0; i < 3 * Format.CacheLimit; i++) {
            Format.get("0\"" + i + "\"", Locale.US).format(1);
        }
        final Field field =
            Format.class.getDeclaredField("thousandSeparatorTokenMap");
        field.setAccessible(true);
        final int size = ((Map<?, ?>) field.get(null)).size();
        assertTrue("size " + size, size <= Format.CacheLimit);
        assertEquals(
            "1,234,567", Format.get("#,###,###", Locale.US).format(1234567));
        assertEquals(
            "12,34,567", Format.get("#,##,###", Locale.US).format(1234567));
    }

    // Parser

    public void testNesting() throws Exception {
        final String[][] patterns = {
            {"(", "1", ")"},
            {"NOT ", "1 = 1", ""},
            {"IIF(1 = 1, ", "1", ", 2)"},
            {"CASE WHEN 1 = 1 THEN ", "1", " END"},
            {"CAST(", "1", " AS NUMERIC)"},
            {"Count({", "[Gender].[Gender].Members", "})"},
            {"1 + ", "1", ""},
            {"", "[Gender].[Gender].CurrentMember", ".Parent"},
        };
        for (String[] p : patterns) {
            for (int depth : new int[] {1100, 20000}) {
                final String exp =
                    repeat(p[0], depth) + p[1] + repeat(p[2], depth);
                assertFails("nested too deeply", query(measure(exp)));
                assertFails(
                    "nested too deeply", query(measure("'" + exp + "'")));
                assertFails(
                    "nested too deeply",
                    new Callable<Object>() {
                        public Object call() {
                            return getConnection().parseExpression(exp);
                        }
                    });
            }
        }
        // The nesting is counted for each expression.
        query(measure(repeat("(", 200) + "1" + repeat(")", 200))).call();
        query(measure(repeat("1 + ", 900) + "1")).call();
        query(
            measure(
                "Count({[Gender].[F]" + repeat(", ([Gender].[F])", 2000)
                + "})"))
            .call();
        final String set =
            "{[Gender].[Gender].Members}" + repeat(" AS x", 20000);
        assertFails(
            "nested too deeply",
            query("select " + set + " on 0 from [Sales]"));
    }

    /** Waits for a minute, or until it is interrupted. */
    public static class WaitUdf implements UserDefinedFunction {
        public Object execute(Evaluator evaluator, Argument[] arguments) {
            worker = Thread.currentThread();
            try {
                Thread.sleep(60000);
            } catch (InterruptedException e) {
                throw new RuntimeException("interrupted");
            }
            return 0;
        }

        public String getName() {
            return "WaitUdf";
        }

        public String getDescription() {
            return "";
        }

        public Syntax getSyntax() {
            return Syntax.Function;
        }

        public Type getReturnType(Type[] parameterTypes) {
            return new NumericType();
        }

        public Type[] getParameterTypes() {
            return new Type[] {new NumericType()};
        }

        public String[] getReservedWords() {
            return null;
        }
    }

    /** Tells which thread runs the query. */
    public static class MarkUdf extends WaitUdf {
        public Object execute(Evaluator evaluator, Argument[] arguments) {
            worker = Thread.currentThread();
            return 0;
        }
    }
}

// End QueryLimitsTest.java
