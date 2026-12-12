package org.lareferencia.core.entity.indexing.elastic;

import java.util.List;
import java.util.UUID;

/** Final counts for a page. An unknown write may already exist in Elasticsearch. */
public record ElasticPageResult(int selected, int confirmed, List<Issue> issues, String stopReason) {
    public enum Outcome { REJECTED, UNKNOWN, FAILED_BEFORE_SEND }
    public record Issue(UUID uuid, String index, Outcome outcome, String reason) {}

    public int getRejected() { return count(Outcome.REJECTED); }
    public int getUnknown() { return count(Outcome.UNKNOWN); }
    public int getFailedBeforeSend() { return count(Outcome.FAILED_BEFORE_SEND); }
    public int getPending() { return selected - confirmed - issues.size(); }

    private int count(Outcome outcome) {
        return (int) issues.stream().filter(issue -> issue.outcome() == outcome).count();
    }

    @Override public String toString() {
        return String.format("selected=%d confirmed=%d rejected=%d unknown=%d failedBeforeSend=%d pending=%d",
                selected, confirmed, getRejected(), getUnknown(), getFailedBeforeSend(), getPending())
                + (stopReason == null ? "" : "\nStopped: " + stopReason) + (issues.isEmpty() ? "" : "\n" + issues);
    }
}
