/*
// This software is subject to the terms of the Eclipse Public License v1.0
// Agreement, available at the following URL:
// http://www.eclipse.org/legal/epl-v10.html.
// You must accept the terms of that agreement to use this software.
*/
package mondrian.rolap;

import mondrian.olap.Result;
import mondrian.server.Execution;

import java.util.concurrent.Callable;
import java.util.concurrent.FutureTask;

/**
 * Runs one query on a thread of {@link RolapResultShepherd}, and can stop that
 * thread after the query was canceled or has timed out.
 *
 * <p>The thread is interrupted, which ends functions that sleep or wait and
 * functions that check for it. It is not interrupted while it reads from a
 * database: embedded databases close their files if that happens. SQL
 * statements are canceled by {@link Execution#cancelSqlStatements()}.
 */
class ShepherdTask extends FutureTask<Result> {
    private static final ThreadLocal<ShepherdTask> CURRENT =
        new ThreadLocal<ShepherdTask>();

    final Execution execution;

    // All guarded by this.
    private Thread runner;
    private int sqlCount;
    private boolean canceledBefore;

    ShepherdTask(Execution execution, Callable<Result> callable) {
        super(callable);
        this.execution = execution;
    }

    @Override
    public void run() {
        synchronized (this) {
            runner = Thread.currentThread();
        }
        CURRENT.set(this);
        try {
            super.run();
        } finally {
            CURRENT.remove();
            synchronized (this) {
                runner = null;
            }
            // The thread goes back to the pool.
            Thread.interrupted();
        }
    }

    /**
     * Releases the caller, and stops the thread if it does not stop by itself
     * before this method is called again.
     *
     * @return whether the thread has stopped
     */
    synchronized boolean stop() {
        cancel(false);
        if (runner == null) {
            return true;
        }
        if (canceledBefore && sqlCount == 0) {
            runner.interrupt();
        }
        canceledBefore = true;
        return false;
    }

    /**
     * Tells the task of the current thread, if any, that the thread is about
     * to use a database connection.
     *
     * @return task on which to call {@link #leaveSql()}, or null
     */
    static ShepherdTask enterSql() {
        final ShepherdTask task = CURRENT.get();
        if (task != null) {
            synchronized (task) {
                ++task.sqlCount;
            }
        }
        return task;
    }

    synchronized void leaveSql() {
        --sqlCount;
    }
}

// End ShepherdTask.java
