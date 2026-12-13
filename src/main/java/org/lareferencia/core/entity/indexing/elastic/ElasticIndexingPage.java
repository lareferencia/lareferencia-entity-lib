package org.lareferencia.core.entity.indexing.elastic;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Coordinates admission, write acknowledgements and bounded draining for one page. */
final class ElasticIndexingPage {
    // A null entry is still preparing its payload. A retry already has a definite response.
    private record Attempt(String index, ElasticPageResult.Issue previousFailure) {}
    private final Map<UUID, Attempt> active = new HashMap<>();
    private final List<ElasticPageResult.Issue> issues = new ArrayList<>();
    private int selected;
    private int confirmed;
    private String stopReason;
    private boolean sealed;

    synchronized boolean admit(UUID id, int capacity, long timeoutMillis) {
        selected++;
        long deadline = deadline(timeoutMillis);
        while (stopReason == null && active.size() >= capacity) {
            if (!waitUntil(deadline)) stop("Timed out or interrupted waiting for an indexing slot");
        }
        if (stopReason != null || sealed) return false;
        active.put(id, null); // The document has not been submitted to the HTTP client yet.
        return true;
    }

    synchronized boolean beginWrite(UUID id, String index) {
        if (stopReason != null || !active.containsKey(id)) return false;
        active.put(id, new Attempt(index, null));
        return true;
    }

    synchronized boolean confirm(UUID id) {
        if (active.containsKey(id)) {
            confirmed++;
            done(id);
            return true;
        }
        return false;
    }

    synchronized void fail(UUID id, String index, ElasticPageResult.Outcome outcome, String reason) {
        if (!active.containsKey(id)) return; // A drain timeout already recorded the final outcome.
        issues.add(new ElasticPageResult.Issue(id, index, outcome, reason));
        active.remove(id);
        stop(reason);
    }

    synchronized void done(UUID id) {
        var attempt = active.remove(id);
        if (attempt != null && attempt.previousFailure() != null) issues.add(attempt.previousFailure());
        notifyAll();
    }

    /** The previous attempt was definitely rejected or never connected. Wake early on a page failure. */
    synchronized boolean waitForRetry(ElasticPageResult.Issue failure, long delayMillis) {
        UUID id = failure.uuid();
        if (!active.containsKey(id)) return false;
        active.put(id, new Attempt(failure.index(), failure));
        long deadline = deadline(delayMillis);
        while (stopReason == null && System.nanoTime() < deadline) {
            if (!waitUntil(deadline)) break;
        }
        return stopReason == null && !Thread.currentThread().isInterrupted();
    }

    synchronized boolean stopped() { return stopReason != null; }
    synchronized int activeCount() { return active.size(); }

    synchronized ElasticPageResult finish(long timeoutMillis) {
        sealed = true;
        long deadline = deadline(timeoutMillis);
        while (!active.isEmpty()) {
            if (!waitUntil(deadline)) {
                stop("Timed out or interrupted waiting for page writes");
                active.forEach((id, attempt) -> {
                    if (attempt == null) return;
                    if (attempt.previousFailure() != null) issues.add(attempt.previousFailure());
                    else issues.add(new ElasticPageResult.Issue(id, attempt.index(),
                            ElasticPageResult.Outcome.UNKNOWN, "No write acknowledgement before page closure"));
                });
                active.clear();
                break;
            }
        }
        return new ElasticPageResult(selected, confirmed, List.copyOf(issues), stopReason);
    }

    private void stop(String reason) {
        if (stopReason == null) stopReason = reason;
        notifyAll();
    }

    private static long deadline(long millis) {
        return System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    }

    private boolean waitUntil(long deadline) {
        long left = deadline - System.nanoTime();
        if (left <= 0) return false;
        try {
            TimeUnit.NANOSECONDS.timedWait(this, left);
            return true;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return false;
        }
    }
}
