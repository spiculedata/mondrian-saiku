/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
*/
package mondrian.server;

/**
 * Lets a loop that only works in memory notice that its query was canceled or
 * has timed out. Cheap enough to call for each element.
 */
public class CancelCheck {
    private static final int INTERVAL = 1024;

    private final Execution execution;
    private int count;

    public CancelCheck(Execution execution) {
        this.execution = execution;
    }

    /** Creates a check for the query of the current thread, if any. */
    public static CancelCheck ofCurrentQuery() {
        final Locus locus = Locus.peekOrNull();
        return new CancelCheck(locus == null ? null : locus.execution);
    }

    /**
     * Throws if the query must stop.
     *
     * @throws mondrian.olap.QueryCanceledException if it was canceled
     * @throws mondrian.olap.QueryTimeoutException if it has timed out
     */
    public void step() {
        if (++count >= INTERVAL) {
            count = 0;
            if (execution != null) {
                execution.checkCancelOrTimeout();
            }
        }
    }
}

// End CancelCheck.java
