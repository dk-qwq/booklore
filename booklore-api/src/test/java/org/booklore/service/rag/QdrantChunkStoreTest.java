package org.booklore.service.rag;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QdrantChunkStoreTest {
    private static final String URL = "http://localhost:6333";
    private static final List<Float> VECTOR = Collections.nCopies(768, 1f);
    private static final EpubLocator LOCATOR = new EpubLocator(2, "ch.xhtml", "Chapter", 3, 0, 12,
            "White", "", "Rabbit");

    private static IndexSource source(long library, long file, String revision) {
        return new IndexSource(library, 42, file, "Title", Path.of("private.epub"), "hash", revision);
    }

    @Test
    void resumeChecksEveryPageAndRejectsStaleTextRevisionAndInvalidVectors() throws IOException {
        var mapper = new JsonMapper();
        var chunks = IntStream.range(0, 7).mapToObj(i -> new EpubChunk(i, "text" + i, LOCATOR)).toList();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var url = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var store = new QdrantChunkStore(mapper, RagTestProperties.gemini("resume"), url, "")) {
            var points = mapper.createArrayNode();
            for (var chunk : chunks) {
                int i = chunk.chunkIndex();
                var point = points.addObject();
                point.put("id", store.chunkId(81, "v5", i).toString());
                point.set("vector", mapper.valueToTree(switch (i) {
                    case 2 -> List.of(1f);
                    case 3 -> Collections.nCopies(768, 0f);
                    default -> VECTOR;
                }));
                if (i == 5) ((tools.jackson.databind.node.ArrayNode) point.get("vector")).setNull(0);
                var payload = point.putObject("payload");
                payload.put("library_id", 7).put("book_id", 42).put("book_file_id", 81)
                        .put("file_hash", "hash").put("revision", i == 4 ? "v4" : "v5")
                        .put("chunk_index", i).put("level", 0).put("text", i == 1 ? "stale" : chunk.text());
                payload.set("source_locator", mapper.rebuild()
                        .propertyNamingStrategy(tools.jackson.databind.PropertyNamingStrategies.SNAKE_CASE)
                        .build().valueToTree(LOCATOR));
            }
            server.createContext("/collections/resume/points/scroll", exchange -> {
                try (exchange) {
                    var request = mapper.readTree(exchange.getRequestBody().readAllBytes());
                    var page = mapper.createObjectNode();
                    var items = page.putArray("points");
                    if (request.path("with_vector").asBoolean()) {
                        if (request.has("offset")) items.add(points.get(6));
                        else {
                            for (int i = 0; i < 6; i++) items.add(points.get(i));
                            page.put("next_page_offset", "next");
                        }
                    }
                    var bytes = mapper.writeValueAsBytes(Map.of("status", "ok", "result", page));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
            });
            server.start();
            assertThat(store.reusableChunks(source(7, 81, "v5"), chunks)).containsExactlyInAnyOrder(0, 6);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void multiParagraphPayloadRoundTripsWithFirstParagraphLocator() throws IOException {
        var mapper = new JsonMapper();
        var requests = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String root = "/collections/test_roundtrip";
        server.createContext(root, exchange -> {
            try (exchange) {
                var path = exchange.getRequestURI().getPath().substring(root.length());
                var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                String result = switch (path) {
                    case "/exists" -> "{\"exists\":false}";
                    case "" -> "true";
                    case "/index" -> "{\"status\":\"completed\"}";
                    case "/points" -> {
                        requests.add(body);
                        yield "{\"status\":\"completed\"}";
                    }
                    case "/points/query" -> {
                        var point = mapper.readTree(requests.getFirst()).at("/points/0");
                        yield mapper.writeValueAsString(Map.of("points", List.of(Map.of(
                                "id", point.required("id"), "payload", point.required("payload"), "score", 0.9))));
                    }
                    default -> throw new IllegalArgumentException(path);
                };
                var bytes = ("{\"status\":\"ok\",\"result\":" + result + "}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var url = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var store = new QdrantChunkStore(mapper, RagTestProperties.gemini("test_roundtrip"), url, "")) {
            var locator = new EpubLocator(1, "ch1.xhtml", "出发", 7, 3, 4, "乙", "甲😀", "");
            var chunk = new EpubChunk(2, "乙\n\n尾段", locator);
            store.upsertChunks(source(7, 81, "v4"), List.of(chunk), List.of(VECTOR));
            assertThat(mapper.readTree(requests.getFirst()).at("/points/0/payload/source_locator/start_offset")
                    .asInt()).isEqualTo(3);
            var result = store.search(7, VECTOR, 1).getFirst().chunk();
            assertThat(result.text()).isEqualTo(chunk.text());
            assertThat(result.locator()).isEqualTo(locator);
            assertThat(result.chunkId()).isEqualTo(store.chunkId(81, "v4", 2));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void sendsQdrantRequestsWithoutAnHttp2Upgrade() throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/collections/test_ollama/points/count", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                if (exchange.getRequestHeaders().containsKey("Upgrade")) {
                    exchange.sendResponseHeaders(400, -1);
                    return;
                }
                var response = "{\"status\":\"ok\",\"result\":{\"count\":2}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();
            var store = new QdrantChunkStore(new JsonMapper(), RagTestProperties.ollama(url), url, "");
            assertThat(store.countChunks(1, "revision")).isEqualTo(2);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void reusesWarmConnectionsButExpiresBeforeRemoteIdleTimeout() throws Exception {
        var ports = new CopyOnWriteArrayList<Integer>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                ports.add(exchange.getRemoteAddress().getPort());
                exchange.getRequestBody().readAllBytes();
                var response = "{\"status\":\"ok\",\"result\":{\"count\":1}}".getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        var url = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var store = new QdrantChunkStore(new JsonMapper(), RagTestProperties.ollama(url), url, "")) {
            store.countChunks(1, "a");
            store.countChunks(1, "a");
            Thread.sleep(2200);
            store.countChunks(1, "a");
            assertThat(ports).hasSize(3);
            assertThat(ports.get(1)).isEqualTo(ports.getFirst());
            assertThat(ports.getLast()).isNotEqualTo(ports.getFirst());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsGeminiVectorsInOllamaCollectionBeforeSending() {
        var props = RagTestProperties.ollama("http://localhost:1");
        var store = new QdrantChunkStore(new JsonMapper(), props, "http://localhost:1", "");
        assertThatThrownBy(() -> store.search(1, VECTOR, 1))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("1024");
    }

    @ParameterizedTest
    @ValueSource(strings = {"disconnectOnce", "disconnectAlways", "badRequest", "unavailableOnce"})
    void retriesTransientFailuresWithTheSamePoints(String scenario) throws IOException {
        var requests = new CopyOnWriteArrayList<String>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String root = "/collections/test_retry";
        server.createContext(root, exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath().substring(root.length());
                var body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
                if (path.equals("/points")) {
                    requests.add(body);
                    if (scenario.equals("badRequest")) {
                        exchange.sendResponseHeaders(400, -1);
                        return;
                    }
                    if (scenario.equals("unavailableOnce") && requests.size() == 1) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    // Close after consuming the entire batch, before sending any response headers.
                    if (requests.size() == 1 || scenario.equals("disconnectAlways")) return;
                }
                String result = switch (path) {
                    case "/exists" -> "{\"exists\":false}";
                    case "" -> "true";
                    case "/index", "/points" -> "{\"status\":\"completed\"}";
                    default -> throw new IllegalArgumentException(path);
                };
                var bytes = ("{\"status\":\"ok\",\"result\":" + result + "}").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        try {
            var url = "http://127.0.0.1:" + server.getAddress().getPort();
            var store = new QdrantChunkStore(new JsonMapper(), RagTestProperties.gemini("test_retry"), url, "");
            Runnable upsert = () -> store.upsertChunks(source(1, 3, "a"),
                    List.of(new EpubChunk(12, "text", LOCATOR)), List.of(VECTOR));
            switch (scenario) {
                case "disconnectOnce", "unavailableOnce" -> {
                    var retries = new java.util.concurrent.atomic.AtomicInteger();
                    ScopedValue.where(RagHttpRetry.ON_RETRY, (Runnable) retries::incrementAndGet).run(upsert);
                    assertThat(retries.get()).isEqualTo(1);
                    assertThat(requests).hasSize(2);
                }
                case "disconnectAlways" -> {
                    assertThatThrownBy(upsert::run).isInstanceOf(ResourceAccessException.class);
                    assertThat(requests).hasSize(4);
                }
                case "badRequest" -> {
                    assertThatThrownBy(upsert::run).isInstanceOf(HttpClientErrorException.BadRequest.class);
                    assertThat(requests).hasSize(1);
                }
            }
            assertThat(requests).containsOnly(requests.getFirst());
            assertThat(requests.getFirst()).contains(store.chunkId(3, "a", 12).toString());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsInvalidBatchesBeforeContactingQdrant() {
        var store = new QdrantChunkStore(new JsonMapper(), RagTestProperties.gemini("unused"), "http://localhost:1", "");
        var source = source(1, 10, "a");
        var chunk = new EpubChunk(7, "text", LOCATOR);
        assertThatThrownBy(() -> store.upsertChunks(source, List.of(chunk), List.of()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.upsertChunks(source, List.of(chunk, chunk), List.of(VECTOR, List.of(1f))))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> store.search(1, Collections.nCopies(768, Float.NaN), 1))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_LOCAL_QDRANT_TESTS", matches = "true")
    void acceptsExistingDefaultVectorUnderEmptyName() {
        String collection = "booklore_test_" + UUID.randomUUID();
        var client = RestClient.create(URL);
        String path = "/collections/" + collection;
        client.put().uri(path).body(Map.of("vectors", Map.of("", Map.of("size", 768, "distance", "Cosine"))))
                .retrieve().toBodilessEntity();
        try {
            var store = new QdrantChunkStore(new JsonMapper(), RagTestProperties.gemini(collection), URL, "");
            store.ensureCollection();
            store.upsertChunks(source(1, 10, "a"), List.of(new EpubChunk(0, "test", LOCATOR)), List.of(VECTOR));
            assertThat(store.search(1, VECTOR, 1)).hasSize(1);
        } finally {
            client.delete().uri(path).retrieve().toBodilessEntity();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "RUN_LOCAL_QDRANT_TESTS", matches = "true")
    void roundTripsAcrossPagesLibrariesAndRevisions() {
        String collection = "booklore_test_" + UUID.randomUUID();
        var store = new QdrantChunkStore(new JsonMapper(), RagTestProperties.gemini(collection), URL, "");
        var source = source(1, 10, "a");
        var chunks = IntStream.range(0, 129)
                .mapToObj(i -> new EpubChunk(i, "White\n Rabbit " + i, LOCATOR)).toList();
        try {
            store.upsertChunks(source, chunks.subList(0, 128), Collections.nCopies(128, VECTOR));
            store.ensureCollection();
            var last = chunks.getLast();
            store.upsertChunks(source, List.of(last), List.of(VECTOR));
            store.upsertChunks(source, List.of(last), List.of(VECTOR));
            assertThat(store.countChunks(10, "a")).isEqualTo(129);
            var id = store.chunkId(10, "a", 128);
            var expected = new StoredChunk(id, 128, last.text(), LOCATOR, 1, 42, 10, "hash", "a", 0);
            assertThat(store.findChunk(1, id)).contains(expected);
            assertThat(store.findChunk(2, id)).isEmpty();
            store.upsertChunks(source(2, 20, "a"), List.of(last), List.of(VECTOR));
            assertThat(store.search(2, VECTOR, 5)).singleElement().satisfies(hit -> {
                assertThat(hit.chunk().libraryId()).isEqualTo(2);
                assertThat(hit.score()).isGreaterThan(0.99);
            });
            assertThat(store.findQuote(1, "White\u00a0Rabbit", 200)).hasSize(129).contains(expected);
            assertThat(store.findQuote(1, "Rabbit", 2)).hasSize(2);
            store.upsertChunks(source(1, 10, "b"), List.of(last), List.of(VECTOR));
            assertThat(store.listRevisions(10)).containsExactlyInAnyOrder("a", "b");
            store.deleteRevision(10, "a");
            assertThat(store.listRevisions(10)).containsExactly("b");
            store.deleteBookFile(10);
            assertThat(store.listRevisions(10)).isEmpty();
            assertThat(store.countChunks(20, "a")).isOne();
        } finally {
            RestClient.create(URL).delete().uri("/collections/" + collection).retrieve().toBodilessEntity();
        }
    }
}
