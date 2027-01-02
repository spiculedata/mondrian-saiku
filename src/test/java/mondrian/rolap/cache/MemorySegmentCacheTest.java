/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
*/
package mondrian.rolap.cache;

import mondrian.rolap.BitKey;
import mondrian.spi.SegmentBody;
import mondrian.spi.SegmentColumn;
import mondrian.spi.SegmentHeader;
import mondrian.util.ByteString;

import junit.framework.TestCase;

import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

/** The default segment cache is used by all queries of a server at once. */
public class MemorySegmentCacheTest extends TestCase {
    private static final int THREADS = 8;
    private static final int ROUNDS = 20;
    private static final int HEADERS = 500;

    private static SegmentHeader header(int i) {
        return new SegmentHeader(
            "schema",
            new ByteString(new byte[] {1}),
            "cube",
            "measure " + i,
            Collections.<SegmentColumn>emptyList(),
            Collections.<String>emptyList(),
            "fact",
            BitKey.Factory.makeBitKey(1),
            Collections.<SegmentColumn>emptyList());
    }

    /** Each thread keeps the even ones of its own headers. */
    public void testThreadsPutRemoveAndListAtTheSameTime() throws Exception {
        final MemorySegmentCache cache = new MemorySegmentCache();
        final SegmentBody body = Mockito.mock(SegmentBody.class);
        final CountDownLatch start = new CountDownLatch(1);
        final ExecutorService executor = Executors.newFixedThreadPool(THREADS);
        final Set<SegmentHeader> expected = new HashSet<SegmentHeader>();
        try {
            final List<Future<?>> futures = new ArrayList<Future<?>>();
            for (int t = 0; t < THREADS; t++) {
                final List<SegmentHeader> own = new ArrayList<SegmentHeader>();
                for (int i = 0; i < HEADERS; i++) {
                    final SegmentHeader header = header(t * HEADERS + i);
                    own.add(header);
                    if (i % 2 == 0) {
                        expected.add(header);
                    }
                }
                futures.add(
                    executor.submit(
                        () -> {
                            start.await();
                            for (int round = 0; round < ROUNDS; round++) {
                                for (SegmentHeader header : own) {
                                    cache.put(header, body);
                                }
                                cache.getSegmentHeaders();
                                for (int i = 1; i < HEADERS; i += 2) {
                                    assertTrue(cache.remove(own.get(i)));
                                }
                            }
                            return null;
                        }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(1, TimeUnit.MINUTES);
            }
        } finally {
            executor.shutdownNow();
        }
        final List<SegmentHeader> headers = cache.getSegmentHeaders();
        assertEquals(expected.size(), headers.size());
        assertEquals(expected, new HashSet<SegmentHeader>(headers));
    }
}

// End MemorySegmentCacheTest.java
