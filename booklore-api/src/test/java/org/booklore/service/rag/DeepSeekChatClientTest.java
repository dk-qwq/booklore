package org.booklore.service.rag;

import com.sun.net.httpserver.HttpServer;
import org.booklore.model.dto.request.ChatTurn;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class DeepSeekChatClientTest {
    private final JsonMapper mapper = new JsonMapper();
    private HttpServer server;
    private volatile JsonNode request;
    private volatile String authorization;

    private DeepSeekChatClient respondWith(String content) throws IOException {
        var message = Map.of("message", Map.of("content", content));
        byte[] response = mapper.writeValueAsBytes(Map.of("choices", List.of(message)));
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", exchange -> {
            try (exchange) {
                authorization = exchange.getRequestHeaders().getFirst("Authorization");
                request = mapper.readTree(exchange.getRequestBody());
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, response.length);
                exchange.getResponseBody().write(response);
            }
        });
        server.start();
        return new DeepSeekChatClient(mapper, "test-key", "test-model",
                "http://127.0.0.1:" + server.getAddress().getPort() + "/chat/completions");
    }

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void missingKeyStopsChatBeforeSendingEvidence() {
        var client = new DeepSeekChatClient(mapper, " ", "test-model", "http://127.0.0.1:1");
        assertThatThrownBy(() -> client.generateAnswer("question", List.of(), List.of()))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DEEPSEEK_API_KEY");
    }

    @Test
    void rewritesOnlyFollowUpsAndKeepsHistoryInOrder() throws IOException {
        var client = respondWith("白兔拿出了什么？");
        assertThat(client.rewriteQuery("谁跑过去了？", List.of())).isEqualTo("谁跑过去了？");
        assertThat(request).isNull();

        var previous = new ChatTurn();
        previous.setRole("assistant");
        previous.setContent("一只白兔。");
        assertThat(client.rewriteQuery("它拿出了什么？", List.of(previous))).isEqualTo("白兔拿出了什么？");
        assertThat(authorization).isEqualTo("Bearer test-key");
        assertThat(request.path("model").asString()).isEqualTo("test-model");
        var messages = request.path("messages");
        assertThat(messages.size()).isEqualTo(3);
        assertThat(messages.at("/0/role").asString()).isEqualTo("system");
        assertThat(messages.at("/1/role").asString()).isEqualTo("assistant");
        assertThat(messages.at("/1/content").asString()).isEqualTo(previous.getContent());
        assertThat(messages.at("/2/role").asString()).isEqualTo("user");
        assertThat(messages.at("/2/content").asString()).isEqualTo("它拿出了什么？");
    }

    @Test
    void sendsOnlyPromptEvidenceAndParsesCitations() throws IOException {
        var client = respondWith("""
                {"answer":"怀表","source_ids":[1,1],"insufficient_evidence":false}
                """);
        var locator = new EpubLocator(2, "ch.xhtml", "第一章", 1, 0, 7, "掏出了怀表", "", "");
        var chunk = new StoredChunk(UUID.randomUUID(), 7, "白兔掏出了怀表", locator, 1, 2, 3, "hash", "rev", 0);
        var evidence = new Evidence(1, "爱丽丝", chunk);

        var answer = client.generateAnswer("拿出了什么？", List.of(), List.of(evidence));

        assertThat(answer).isEqualTo(new ModelAnswer("怀表", List.of(1), false));
        assertThat(request.at("/response_format/type").asString()).isEqualTo("json_object");
        var prompt = mapper.readTree(request.at("/messages/1/content").asString());
        assertThat(prompt).isEqualTo(mapper.readTree("""
                {"question":"拿出了什么？","evidence":[
                  {"source_index":1,"book_title":"爱丽丝","chapter":"第一章","text":"白兔掏出了怀表"}
                ]}
                """));
    }

    @Test
    void acceptsAnExplicitLackOfEvidence() {
        var client = new DeepSeekChatClient(mapper, "", "test-model", "http://127.0.0.1:1");
        var answer = client.parseAnswer("""
                {"answer":"无法确定","source_ids":[],"insufficient_evidence":true}
                """, 0);
        assertThat(answer).isEqualTo(new ModelAnswer("无法确定", List.of(), true));
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "\"source_ids\":[],\"insufficient_evidence\":false",
            "\"source_ids\":[1],\"insufficient_evidence\":true",
            "\"source_ids\":[0],\"insufficient_evidence\":false",
            "\"source_ids\":[1,3],\"insufficient_evidence\":false"
    })
    void rejectsContradictoryOrOutOfRangeCitations(String fields) {
        var client = new DeepSeekChatClient(mapper, "", "test-model", "http://127.0.0.1:1");
        assertThatThrownBy(() -> client.parseAnswer("{\"answer\":\"text\"," + fields + "}", 2))
                .isInstanceOf(IllegalStateException.class);
    }
}
