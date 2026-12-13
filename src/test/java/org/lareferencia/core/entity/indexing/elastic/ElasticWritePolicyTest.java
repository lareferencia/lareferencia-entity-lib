package org.lareferencia.core.entity.indexing.elastic;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import java.util.Map;
import java.util.Optional;
import org.apache.http.HttpHost;
import org.lareferencia.core.entity.domain.Entity;
import org.lareferencia.core.entity.domain.EntityType;
import org.lareferencia.core.entity.indexing.nested.config.EntityIndexingConfig;
import org.lareferencia.core.entity.indexing.service.EntityIndexingService;
import org.lareferencia.core.entity.repositories.jpa.EntityRepository;
import org.lareferencia.core.entity.services.EntityDataService;
import org.lareferencia.core.entity.services.EntityLoadingMonitorService;
import org.lareferencia.core.entity.services.EntityModelCache;
import org.lareferencia.core.entity.workers.EntityIndexingRunningContext;
import org.lareferencia.core.entity.workers.EntityIndexingWorker;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import static org.mockito.Mockito.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.opensearch.client.RestClient;
import org.opensearch.client.RestHighLevelClient;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.util.ReflectionTestUtils.*;

class ElasticWritePolicyTest {
    private static final UUID ID = UUID.fromString("12345678-0000-0000-0000-000000000001");
    private final JSONElasticEntityIndexerThreadedImpl adapter = new JSONElasticEntityIndexerThreadedImpl();
    private final ElasticIndexingPage page = new ElasticIndexingPage();
    private final AtomicInteger requests = new AtomicInteger();
    private final List<String> payloads = new ArrayList<>();
    private HttpServer server;

    @BeforeEach void setup() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var client = new RestHighLevelClient(RestClient.builder(new HttpHost("127.0.0.1", server.getAddress().getPort()))
                .setRequestConfigCallback(config -> config.setSocketTimeout(500)));
        setField(adapter, "elasticClient", client);
        setField(adapter, "indexingThreads", 1);
        setField(adapter, "maxConcurrentTasksConfig", 1);
        setField(adapter, "maxRetries", 3);
        setField(adapter, "circuitBreakerMaxFailures", 10);
        invokeMethod(adapter, "initializeThreading");
        assertTrue(page.admit(ID, 2, 1000));
    }

    @AfterEach void close() throws Exception {
        server.stop(0);
        adapter.close();
    }

    private void serve(int status, String retryAfter, int acceptOnAttempt) {
        server.createContext("/", exchange -> {
            int attempt = requests.incrementAndGet();
            payloads.add(exchange.getRequestURI() + " " + new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            if (attempt == acceptOnAttempt) {
                respond(exchange, 201, "{\"_index\":\"people\",\"_id\":\"" + ID
                        + "\",\"_version\":1,\"result\":\"created\",\"_shards\":{\"total\":1,\"successful\":1,\"failed\":0},\"_seq_no\":0,\"_primary_term\":1}");
            } else {
                if (retryAfter != null) exchange.getResponseHeaders().set("Retry-After", retryAfter);
                respond(exchange, status, "{\"status\":" + status
                        + ",\"error\":{\"type\":\"fixture\",\"reason\":\"field year\"}}");
            }
        });
        server.start();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        try (var stream = exchange.getResponseBody()) { stream.write(bytes); }
    }

    private void send() {
        ((ElasticDocumentWriter) getField(adapter, "writer")).write(ID, "{\"year\":1990}", "people", page);
    }

    @Test void first400StopsAdmissionAndDrainsAnAlreadySubmittedWrite() {
        UUID other = UUID.randomUUID();
        assertTrue(page.admit(other, 2, 1000));
        assertTrue(page.beginWrite(other, "people"));
        serve(400, null, -1);
        send();
        assertFalse(page.admit(UUID.randomUUID(), 2, 1000));
        page.confirm(other);
        var result = page.finish(1000);
        assertEquals(1, requests.get());
        assertEquals(3, result.selected());
        assertEquals(1, result.confirmed());
        assertEquals(1, result.getPending());
        assertEquals(1, result.getRejected());
        assertEquals(ID, result.issues().get(0).uuid());
        assertTrue(result.stopReason().contains("field year"), result.stopReason());
    }

    @Test void repeated429UsesTheSameDocumentAndCountsOneConfirmation() {
        serve(429, "0", 3);
        send();
        var result = page.finish(1000);
        assertEquals(3, requests.get());
        assertEquals(1, payloads.stream().distinct().count());
        assertEquals(1, result.confirmed());
        assertNull(result.stopReason());
    }

    @Test void exhausted429StopsAtTheConfiguredAttemptLimit() {
        serve(429, "0", -1);
        send();
        assertEquals(3, requests.get());
        assertEquals(1, page.finish(1000).getRejected());
    }

    @Test void retryAfterBeyondTheBudgetIsReportedWithoutRetryingEarly() {
        serve(429, "3600", -1);
        send();
        assertEquals(1, requests.get());
        assertTrue(page.finish(1000).stopReason().contains("3600000"), "Retry-After should be visible");
    }

    @Test void retryAfterHttpDateBeyondTheBudgetStopsAtTheFirstRejection() {
        var date = java.time.ZonedDateTime.now(java.time.ZoneOffset.UTC).plusHours(1);
        serve(429, date.format(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME), -1);
        send();
        assertEquals(1, requests.get());
        assertEquals(1, page.finish(1000).getRejected());
    }

    @Test void readTimeoutAfterServerReceivedBodyIsUnknownAndNeverResent() throws Exception {
        var received = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        server.createContext("/", exchange -> {
            exchange.getRequestBody().readAllBytes();
            requests.incrementAndGet();
            received.countDown();
            try { release.await(5, TimeUnit.SECONDS); }
            catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
            finally { exchange.close(); }
        });
        server.start();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var task = executor.submit(this::send);
            assertTrue(received.await(3, TimeUnit.SECONDS));
            task.get(4, TimeUnit.SECONDS);
            var result = page.finish(100);
            assertEquals(1, requests.get());
            assertEquals(1, result.getUnknown());
            assertEquals(ID, result.issues().get(0).uuid());
            assertEquals("people", result.issues().get(0).index());
        } finally {
            release.countDown();
            executor.shutdownNow();
        }
    }

    @Test void workerStopsOnSecondPageAndPreservesLegacyAndConfirmedCounts() throws Exception {
        server.createContext("/", exchange -> {
            String id = exchange.getRequestURI().getPath().substring("/people/_doc/".length());
            if (requests.incrementAndGet() <= 2) {
                respond(exchange, 201, "{\"_id\":\"" + id + "\",\"result\":\"created\"}");
            } else {
                respond(exchange, 400, "{\"error\":{\"type\":\"mapper_parsing_exception\",\"reason\":\"field year\"}}");
            }
        });
        server.start();

        var type = mock(EntityType.class);
        when(type.getName()).thenReturn("Person");
        when(type.getId()).thenReturn(1L);
        var entities = List.of(new Entity(type), new Entity(type), new Entity(type), new Entity(type));
        var data = mock(EntityDataService.class);
        for (var entity : entities) {
            setField(entity, "entityTypeId", 1L);
            when(data.getEntityById(entity.getId())).thenReturn(Optional.of(entity));
        }
        when(data.getEntityTypeFromId(1L)).thenReturn(type);
        var models = mock(EntityModelCache.class);
        doReturn(type).when(models).getObjectById(EntityType.class, 1L);
        var config = new EntityIndexingConfig();
        config.setName("people");
        var tx = mock(PlatformTransactionManager.class);
        when(tx.getTransaction(any())).thenAnswer(call -> new SimpleTransactionStatus());
        setField(adapter, "transactionManager", tx);
        setField(adapter, "entityDataService", data);
        setField(adapter, "entityModelCache", models);
        setField(adapter, "configsByEntityType", Map.of("Person", config));
        setField(adapter, "jsonMapper", new ObjectMapper().registerModule(
                new SimpleModule().addSerializer(JSONEntityElastic.class, new JSONEntityElasticSerializer())));

        var repository = mock(EntityRepository.class);
        when(repository.findDistinctEntityByDirtyAndDeletedAndSourceEntities_Provenance_SourceOrderByIdAsc(
                eq(false), eq(false), eq("brc"), any())).thenAnswer(call -> {
                    Pageable request = call.getArgument(3);
                    int start = (int) request.getOffset();
                    assertTrue(start < 4, "Page 3 must never be selected");
                    return new PageImpl<>(entities.subList(start, Math.min(4, start + request.getPageSize())), request, 6);
                });
        var service = mock(EntityIndexingService.class);
        when(service.getIndexer("config", "elastic")).thenReturn(adapter);
        var monitor = new EntityLoadingMonitorService();
        var worker = new EntityIndexingWorker();
        var context = new EntityIndexingRunningContext("config", "elastic");
        context.setProvenanceSource("brc");
        context.setFromPage(1);
        context.setPageSize(2);
        worker.setRunningContext(context);
        setField(worker, "transactionManager", tx);
        setField(worker, "entityRepository", repository);
        setField(worker, "indexingService", service);
        setField(worker, "entityMonitorService", monitor);
        // The Shell reads the result through a Spring class proxy around the transactional worker.
        var proxy = new org.springframework.aop.framework.ProxyFactory(worker);
        proxy.setProxyTargetClass(true);
        var shellWorker = (EntityIndexingWorker) proxy.getProxy();
        shellWorker.run();

        assertNotNull(shellWorker.getExecutionFailure());
        assertEquals(3, requests.get());
        assertEquals(3, monitor.getAllEntitiesSentToIndexCount());
        var report = monitor.getElasticReport();
        assertEquals(2, report.totalConfirmed());
        assertEquals(2, report.page());
        assertEquals(1, report.lastCompletedPage());
        assertEquals(1, report.result().getPending());
        assertEquals(1, report.result().getRejected());
        assertEquals(entities.get(2).getId(), report.result().issues().get(0).uuid());
        assertTrue(monitor.indexingReport().contains("field year"));
        var json = new ObjectMapper().valueToTree(monitor).path("elasticReport");
        assertEquals("brc", json.path("provenance").asText());
        assertEquals(1, json.path("result").path("rejected").asInt());
    }

    @Test void drainDeadlineSeparatesOutstandingHttpFromUnsentWorkAndFreezesTheReport() {
        assertTrue(page.beginWrite(ID, "people"));
        assertTrue(page.admit(UUID.randomUUID(), 2, 100));
        var result = page.finish(0);
        assertEquals(1, result.getPending());
        assertEquals(1, result.getUnknown());
        page.confirm(ID);
        assertEquals(result, page.finish(0));
    }
}
