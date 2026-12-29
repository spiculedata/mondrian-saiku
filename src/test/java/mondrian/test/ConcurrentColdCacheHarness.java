/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
//
// Copyright (C) 2026 Spicule
// All Rights Reserved.
*/
package mondrian.test;

import mondrian.olap.Connection;
import mondrian.olap.DriverManager;
import mondrian.olap.Query;
import mondrian.olap.Result;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.*;
import java.util.concurrent.*;

/**
 * Load harness: many users run distinct Saiku-shaped MDX against a cold cache
 * at once, and every answer is compared with the answer the same query gives
 * one user on a flushed cache.
 *
 * <p>Not part of the default build (the class name does not end in "Test").
 * Run it on purpose:</p>
 *
 * <pre>
 * mvn test -Dtest=ConcurrentColdCacheHarness -DisolatedCacheTestsPhase=none \
 *     -Dharness.threads=20 -Dharness.perThread=8 -Dharness.rounds=10
 * </pre>
 *
 * <p>Each round flushes the schema, so every round starts cold. Failures and
 * differing answers are written to {@code target/harness-failures.txt}.</p>
 */
public class ConcurrentColdCacheHarness extends FoodMartTestCase {

    private static final long ROUND_TIMEOUT_MINUTES = 10;

    private static final String[] MEASURES = {
        "[Measures].[Unit Sales]", "[Measures].[Store Sales]",
        "[Measures].[Store Cost]", "[Measures].[Sales Count]",
        "[Measures].[Customer Count]", "[Measures].[Profit]",
        "[Measures].[Profit Growth]",
    };

    private static final String[] LEVELS = {
        "[Store].[Stores].[Store Country]", "[Store].[Stores].[Store State]",
        "[Store].[Stores].[Store City]",
        "[Time].[Time].[Year]", "[Time].[Time].[Quarter]",
        "[Time].[Time].[Month]",
        "[Product].[Products].[Product Family]",
        "[Product].[Products].[Product Department]",
        "[Product].[Products].[Product Category]",
        "[Promotion].[Media Type].[Media Type]",
        "[Customer].[Customers].[Country]",
        "[Customer].[Customers].[State Province]",
        "[Customer].[Education Level].[Education Level]",
        "[Customer].[Gender].[Gender]",
        "[Customer].[Marital Status].[Marital Status]",
        "[Store].[Store Type].[Store Type]",
    };

    static List<String> queries(long seed, int count) {
        Random r = new Random(seed);
        List<String> list = new ArrayList<String>();
        for (int i = 0; i < count; i++) {
            List<String> ms = new ArrayList<String>();
            int nm = 1 + r.nextInt(3);
            for (int k = 0; k < nm; k++) {
                String m = MEASURES[r.nextInt(MEASURES.length)];
                if (!ms.contains(m)) {
                    ms.add(m);
                }
            }
            String row1 = LEVELS[r.nextInt(LEVELS.length)];
            String row2 = LEVELS[r.nextInt(LEVELS.length)];
            String rows = "{Hierarchize({" + row1 + ".Members})}";
            if (!dim(row1).equals(dim(row2)) && r.nextBoolean()) {
                rows = "NonEmptyCrossJoin({Hierarchize({" + row1
                    + ".Members})}, {Hierarchize({" + row2 + ".Members})})";
            }
            String with = "";
            int shape = r.nextInt(4);
            if (shape == 1) {
                with = "WITH MEMBER [Measures].[Ratio] AS '"
                    + ms.get(0) + " / [Measures].[Unit Sales]'"
                    + ", FORMAT_STRING = '0.00' ";
                ms.add("[Measures].[Ratio]");
            } else if (shape == 2) {
                rows = "TopCount(" + rows + ", " + (3 + r.nextInt(8)) + ", "
                    + ms.get(0) + ")";
            } else if (shape == 3) {
                rows = "Filter(" + rows + ", " + ms.get(0) + " > 0)";
            }
            String cols = "{" + join(ms) + "}";
            String q = with + "SELECT NON EMPTY " + cols + " ON COLUMNS, "
                + "NON EMPTY " + rows + " ON ROWS FROM [Sales]";
            if (r.nextInt(3) == 0 && !row1.startsWith("[Time]")
                && !rows.contains("[Time]"))
            {
                q += " WHERE {[Time].[Time].[1997]}";
            }
            list.add(q);
        }
        return list;
    }

    private static String dim(String level) {
        return level.substring(0, level.indexOf(']') + 1);
    }

    private static String join(List<String> ms) {
        StringBuilder b = new StringBuilder();
        for (String m : ms) {
            if (b.length() > 0) {
                b.append(", ");
            }
            b.append(m);
        }
        return b.toString();
    }

    private Connection freshConnection() {
        return DriverManager.getConnection(
            getTestContext().getConnectionProperties(), null, null);
    }

    private void flushAll() {
        Connection c = freshConnection();
        c.getCacheControl(null).flushSchemaCache();
        c.close();
    }

    private String run(Connection c, String mdx) {
        Query q = c.parseQuery(mdx);
        Result result = c.execute(q);
        return TestContext.toString(result);
    }

    public void testHarness() throws Exception {
        int threads = Integer.getInteger("harness.threads", 20);
        int rounds = Integer.getInteger("harness.rounds", 5);
        long seed = Long.getLong("harness.seed", 42L);
        int perThread = Integer.getInteger("harness.perThread", 8);

        System.out.println("HARNESS maxMemory MB="
            + Runtime.getRuntime().maxMemory() / 1048576);
        final List<String> qs = queries(seed, threads * perThread);
        // Baseline: one user, cache flushed before each query.
        final Map<String, String> expected = new HashMap<String, String>();
        for (String q : qs) {
            flushAll();
            Connection c = freshConnection();
            try {
                expected.put(q, run(c, q));
            } catch (Throwable t) {
                expected.put(q, "ERROR " + t);
            } finally {
                c.close();
            }
        }
        int total = 0;
        final ConcurrentLinkedQueue<String> errors =
            new ConcurrentLinkedQueue<String>();
        final ConcurrentLinkedQueue<String> wrong =
            new ConcurrentLinkedQueue<String>();
        for (int round = 0; round < rounds; round++) {
            flushAll();
            final List<String> shuffled = new ArrayList<String>(qs);
            Collections.shuffle(shuffled, new Random(seed + round));
            ExecutorService ex = Executors.newFixedThreadPool(threads);
            final CountDownLatch start = new CountDownLatch(1);
            List<Future<?>> fs = new ArrayList<Future<?>>();
            for (int t = 0; t < threads; t++) {
                final List<String> mine = shuffled.subList(
                    t * perThread, (t + 1) * perThread);
                fs.add(ex.submit(new Callable<Void>() {
                    public Void call() throws Exception {
                        start.await();
                        Connection c = freshConnection();
                        try {
                            for (String q : mine) {
                                try {
                                    String got = run(c, q);
                                    if (!got.equals(expected.get(q))) {
                                        wrong.add(q + "\nEXPECTED\n"
                                            + expected.get(q) + "\nGOT\n"
                                            + got);
                                    }
                                } catch (Throwable e) {
                                    StringWriter sw = new StringWriter();
                                    e.printStackTrace(new PrintWriter(sw));
                                    errors.add(q + "\n" + sw);
                                }
                            }
                        } finally {
                            c.close();
                        }
                        return null;
                    }
                }));
            }
            start.countDown();
            try {
                for (Future<?> f : fs) {
                    // A hang is one of the things this harness looks for.
                    f.get(ROUND_TIMEOUT_MINUTES, TimeUnit.MINUTES);
                }
            } finally {
                ex.shutdownNow();
            }
            total += qs.size();
            System.out.println(
                "HARNESS round " + round + " cumulative errors="
                + errors.size() + " wrong=" + wrong.size()
                + " of " + total);
        }
        int baselineErrors = 0;
        for (String v : expected.values()) {
            if (v.startsWith("ERROR")) {
                baselineErrors++;
            }
        }
        System.out.println(
            "HARNESS RESULT queries=" + total + " errors=" + errors.size()
            + " wrong=" + wrong.size() + " baselineErrors=" + baselineErrors);
        java.io.File out = new java.io.File("target/harness-failures.txt");
        PrintWriter pw = new PrintWriter(out);
        for (String e : errors) {
            pw.println("=== ERROR\n" + e);
        }
        for (String w : wrong) {
            pw.println("=== WRONG\n" + w);
        }
        for (Map.Entry<String, String> e : expected.entrySet()) {
            if (e.getValue().startsWith("ERROR")) {
                pw.println("=== BASELINE ERROR\n" + e.getKey() + "\n"
                    + e.getValue());
            }
        }
        pw.close();
        assertEquals(
            "queries that fail even for one user (fix the generator)",
            0, baselineErrors);
        assertEquals("queries that failed under load", 0, errors.size());
        assertEquals("answers that differ from one user's", 0, wrong.size());
    }
}
