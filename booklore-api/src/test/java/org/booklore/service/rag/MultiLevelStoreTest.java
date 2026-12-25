package org.booklore.service.rag;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class MultiLevelStoreTest {
    @Test
    void oneCollectionSupportsMixedSearchAndQuoteMatching() throws Exception {
        var mapper = new JsonMapper();
        var points = new AtomicReference<JsonNode>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String root = "/collections/test_levels";
        server.createContext(root, exchange -> {
            try (exchange) {
                var path = exchange.getRequestURI().getPath().substring(root.length());
                var body = exchange.getRequestBody().readAllBytes();
                Object result = switch (path) {
                    case "/exists" -> Map.of("exists", false);
                    case "" -> true;
                    case "/index" -> Map.of("status", "completed");
                    case "/points" -> {
                        points.set(mapper.readTree(body).required("points"));
                        yield Map.of("status", "completed");
                    }
                    case "/points/query", "/points/scroll" -> {
                        var request = mapper.readTree(body);
                        boolean originalsOnly = false;
                        for (var filter : request.at("/filter/must")) {
                            if ("level".equals(filter.path("key").asString(""))
                                    && filter.at("/match/value").asInt(-1) == 0) {
                                originalsOnly = true;
                            }
                        }
                        var leaf = points.get().get(0);
                        var summary = points.get().get(1);
                        var hits = originalsOnly ? List.of(leaf) : List.of(summary, leaf);
                        yield Map.of("points", hits.stream().map(p -> Map.of(
                                "id", p.required("id"), "payload", p.required("payload"), "score", 0.9)).toList());
                    }
                    default -> throw new IllegalArgumentException(path);
                };
                var bytes = mapper.writeValueAsBytes(Map.of("status", "ok", "result", result));
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var url = "http://127.0.0.1:" + server.getAddress().getPort();
        try (var store = new QdrantChunkStore(mapper, RagTestProperties.gemini("test_levels"), url, "")) {
            var source = new IndexSource(7, 42, 81, "Alice", Path.of("alice.epub"), "hash", "v5");
            var locator = new EpubLocator(1, "ch.xhtml", "开头", 7, 3, 5, "茶会", "去往", "");
            var leaf = new EpubChunk(0, "茶会开始", locator);
            var summary = new EpubChunk(1, "茶会概述", locator, 1);
            var vector = Collections.nCopies(768, 1f);
            store.upsertChunks(source, List.of(leaf, summary), List.of(vector, vector));

            assertEquals(2, points.get().size());
            for (int i = 0; i < 2; i++) {
                var point = points.get().get(i);
                assertEquals(i, point.at("/payload/level").asInt(-1));
                assertEquals(store.chunkId(81, "v5", i).toString(), point.required("id").asString());
            }
            var hits = store.search(7, vector, 2);
            assertEquals(2, hits.size());
            assertEquals(1, hits.getFirst().chunk().level());
            assertEquals(summary.text(), hits.getFirst().chunk().text());
            assertEquals(locator, hits.getFirst().chunk().locator());
            assertEquals(0, hits.getLast().chunk().level());
            assertTrue(store.findQuote(7, "茶会", 2).contains(hits.getLast().chunk()));
            assertEquals(List.of(hits.getLast().chunk()), store.findQuote(7, "开始", 2));
        } finally {
            server.stop(0);
        }
    }
}
