package dev.nanonative.railix.mesh.peer;

import java.util.concurrent.TimeUnit;

/** Counts early refusals on one connection, including readers waiting for a writer slot. */
final class RefusalSlots {
    private long available;
    private long pending;

    RefusalSlots(final long limit) {
        available = limit;
    }

    synchronized boolean acquireBefore(final long deadline) throws InterruptedException {
        pending++;
        boolean acquired = false;
        try {
            while (true) {
                final long remaining = deadline - System.nanoTime();
                if (remaining <= 0) {
                    return false;
                }
                if (available > 0) {
                    available--;
                    acquired = true;
                    return true;
                }
                TimeUnit.NANOSECONDS.timedWait(this, remaining);
            }
        } finally {
            if (!acquired) {
                pending--;
                notifyAll();
            }
        }
    }

    synchronized void release() {
        available++;
        pending--;
        notifyAll();
    }

    synchronized boolean awaitDrained(final long deadline, final Runnable whenDrained) throws InterruptedException {
        while (pending != 0) {
            final long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return false;
            }
            TimeUnit.NANOSECONDS.timedWait(this, remaining);
        }
        whenDrained.run();
        return true;
    }
}
