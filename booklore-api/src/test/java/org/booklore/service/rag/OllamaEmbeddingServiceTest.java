package org.booklore.service.rag;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@Timeout(10)
class OllamaEmbeddingServiceTest {
    private final JsonMapper mapper = new JsonMapper();
    private final List<JsonNode> requests = new CopyOnWriteArrayList<>();
    private final List<Float> first = Collections.nCopies(1024, 0.25f);
    private final List<Float> second = Collections.nCopies(1024, 0.5f);
    private volatile byte[] response;
    private volatile int firstStatus = 200;
    private HttpServer server;
    private OllamaEmbeddingService service;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/embed", exchange -> {
            try (exchange) {
                if (!"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                requests.add(mapper.readTree(exchange.getRequestBody()));
                if (requests.size() == 1 && firstStatus != 200) {
                    exchange.sendResponseHeaders(firstStatus, -1);
                    return;
                }
                var bytes = response;
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var url = "http://127.0.0.1:" + server.getAddress().getPort();
        service = new OllamaEmbeddingService(RagTestProperties.ollama(url), mapper);
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void sendsOneRequestPerNonEmptyBatchAndPreservesDocumentOrder() {
        response = mapper.writeValueAsBytes(Map.of("embeddings", List.of(first, second), "total_duration", 10));
        assertThat(service.embedDocuments("Alice", List.of())).isEmpty();
        assertThat(requests).isEmpty();
        var texts = List.of("白兔", "怀表");
        assertThat(service.embedDocuments("Alice", texts)).containsExactly(first, second);
        assertThat(requests).hasSize(1);
        var body = requests.getFirst();
        assertThat(body.required("model").asString()).isEqualTo("qwen3-embedding:0.6b");
        assertThat(body.required("input")).isEqualTo(mapper.valueToTree(texts));
        assertThat(body.required("keep_alive").asString()).isEqualTo("1800s");
        assertThat(body.required("truncate").booleanValue()).isFalse();
    }

    @Test
    void retriesTheSameEmbeddingBatchAfterGatewayFailure() {
        firstStatus = 502;
        response = mapper.writeValueAsBytes(Map.of("embeddings", List.of(first, second)));
        assertThat(service.embedDocuments("Title", List.of("one", "two"))).containsExactly(first, second);
        assertThat(requests).hasSize(2);
        assertThat(requests.getFirst()).isEqualTo(requests.getLast());
    }

    @Test
    void usesRetrievalInstructionOnlyForQuery() {
        response = mapper.writeValueAsBytes(Map.of("embeddings", List.of(first)));
        assertThat(service.embedQuery("谁拿着怀表？")).isEqualTo(first);
        assertThat(requests.getFirst().at("/input/0").asString()).isEqualTo(
                "Instruct: Given a question, retrieve relevant book passages that answer the question\nQuery: 谁拿着怀表？");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"embeddings\":[]}", "{\"embeddings\":[null]}", "{\"embeddings\":[[1]]}"})
    void rejectsInvalidResponseAndReleasesPermit(String invalid) {
        response = invalid.getBytes(StandardCharsets.UTF_8);
        assertThatThrownBy(() -> service.embedQuery("query")).isInstanceOf(IllegalStateException.class);
        response = mapper.writeValueAsBytes(Map.of("embeddings", List.of(first)));
        assertThat(service.embedQuery("retry")).isEqualTo(first);
    }
}
