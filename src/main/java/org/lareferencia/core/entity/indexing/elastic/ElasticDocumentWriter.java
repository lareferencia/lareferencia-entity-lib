package org.lareferencia.core.entity.indexing.elastic;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.ConnectException;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import org.apache.http.conn.ConnectTimeoutException;
import org.apache.logging.log4j.LogManager;
import org.apache.logging.log4j.Logger;
import org.opensearch.client.Request;
import org.opensearch.client.Response;
import org.opensearch.client.ResponseException;
import org.opensearch.client.RestClient;
import org.springframework.web.util.UriUtils;

import static org.lareferencia.core.entity.indexing.elastic.ElasticPageResult.Outcome.*;

/** One HTTP PUT per attempt. Keep the serialized payload and destination stable across retries. */
final class ElasticDocumentWriter {
    private static final Logger logger = LogManager.getLogger(ElasticDocumentWriter.class);
    private final RestClient client;
    private final ObjectMapper mapper = new ObjectMapper();
    private final int maxRetries;
    private final long waitBudgetMillis;
    private final JSONElasticEntityIndexerThreadedImpl.ElasticCircuitBreaker circuitBreaker;

    ElasticDocumentWriter(RestClient client, int maxRetries, long waitBudgetMillis,
                         JSONElasticEntityIndexerThreadedImpl.ElasticCircuitBreaker circuitBreaker) {
        this.client = client;
        this.maxRetries = maxRetries;
        this.waitBudgetMillis = waitBudgetMillis;
        this.circuitBreaker = circuitBreaker;
    }

    /** Retry only a known rejection or a connection failure before the write was sent. */
    boolean write(UUID id, String json, String index, ElasticIndexingPage current) {
        String path = "/" + UriUtils.encodePathSegment(index, StandardCharsets.UTF_8) + "/_doc/" + id;
        Request request = new Request("PUT", path);
        request.setJsonEntity(json);
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitBudgetMillis);
        int limit = Math.max(1, maxRetries);
        if (circuitBreaker.isOpen()) {
            current.fail(id, index, FAILED_BEFORE_SEND, "Elastic circuit is open");
            return false;
        }

        for (int attempt = 1; current.beginWrite(id, index); attempt++) {
            long delay = -1;
            ElasticPageResult.Outcome outcome;
            String reason;
            try {
                Response response = client.performRequest(request);
                try (var body = response.getEntity().getContent()) {
                    var ack = mapper.readTree(body);
                    String result = ack.path("result").asText();
                    if (!id.toString().equals(ack.path("_id").asText()) || !("updated".equals(result) || "created".equals(result))) {
                        current.fail(id, index, UNKNOWN, "Unexpected acknowledgement for document");
                        return false;
                    }
                }
                circuitBreaker.recordSuccess();
                return current.confirm(id);
            } catch (ResponseException e) {
                var response = e.getResponse();
                int status = response.getStatusLine().getStatusCode();
                reason = "HTTP " + status + " on attempt " + attempt + ": " + rejectionReason(response);
                outcome = status >= 500 || status == 408 ? UNKNOWN : REJECTED;
                if (status != 429) {
                    current.fail(id, index, outcome, reason);
                    return false;
                }
                delay = retryAfterMillis(response.getHeader("Retry-After"));
            } catch (IOException e) {
                reason = e.toString() + " on attempt " + attempt;
                circuitBreaker.recordFailure();
                if (!(e instanceof ConnectException || e instanceof UnknownHostException || e instanceof ConnectTimeoutException)) {
                    current.fail(id, index, UNKNOWN, reason);
                    return false;
                }
                outcome = FAILED_BEFORE_SEND;
            } catch (RuntimeException e) {
                current.fail(id, index, UNKNOWN, e.toString());
                return false;
            }

            if (delay < 0) {
                long backoff = 1000L << Math.min(attempt - 1, 5);
                delay = ThreadLocalRandom.current().nextLong(backoff / 2, backoff + 1);
            }
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (attempt >= limit || delay >= remaining) {
                current.fail(id, index, outcome, reason + "; next retry delay " + delay + " ms");
                return false;
            }
            logger.warn("Index {} UUID {}: {}. Retrying in {} ms", index, id, reason, delay);
            if (!current.waitForRetry(new ElasticPageResult.Issue(id, index, outcome, reason), delay)) {
                current.fail(id, index, outcome, reason + "; retry stopped");
                return false;
            }
            if (System.nanoTime() >= deadline) {
                current.fail(id, index, outcome, reason + "; retry budget exhausted");
                return false;
            }
        }
        return false;
    }

    private static long retryAfterMillis(String value) {
        if (value == null) return -1;
        try {
            return TimeUnit.SECONDS.toMillis(Long.parseLong(value.trim()));
        } catch (NumberFormatException ignored) {
            var date = org.apache.http.client.utils.DateUtils.parseDate(value);
            return date == null ? -1 : Math.max(0, date.getTime() - System.currentTimeMillis());
        }
    }

    private String rejectionReason(Response response) {
        try (var body = response.getEntity().getContent()) {
            var error = mapper.readTree(body).path("error");
            return error.isTextual() ? error.asText() : error.path("type").asText() + ": " + error.path("reason").asText();
        } catch (Exception unreadableBody) {
            return response.getStatusLine().getReasonPhrase();
        }
    }
}
