package org.booklore.service.rag;

import org.booklore.config.RagProperties;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.concurrent.Semaphore;

@Service
@Lazy
@ConditionalOnProperty(
        prefix = "rag.embedding",
        name = "provider",
        havingValue = "ollama"
)
public class OllamaEmbeddingService implements EmbeddingService {
    private final RagProperties.Embedding config;
    private final RestClient client;
    private final Semaphore semaphore;
    private final ObjectMapper mapper;

    private record EmbedResponse(List<List<Float>> embeddings) {
    }

    public OllamaEmbeddingService(RagProperties ragProperties, ObjectMapper objectMapper) {
        config = ragProperties.embedding();

        semaphore = new Semaphore(config.concurrency(), true);

        var factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(config.timeout());
        factory.setReadTimeout(config.timeout());
        var builder = RestClient.builder()
                .baseUrl(config.baseUrl()).requestFactory(factory)
                .defaultHeader("Content-Type", "application/json");
        client = builder.build();

        this.mapper = objectMapper;
    }


    @Override
    public List<List<Float>> embedDocuments(String bookTitle, List<String> texts) {
        return embed(texts);
    }

    @Override
    public List<Float> embedQuery(String query) {
        String input = "Instruct: Given a question, retrieve relevant book passages "
                + "that answer the question\nQuery: " + query;
        return embed(List.of(input)).getFirst();
    }

    private List<List<Float>> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }

        try {
            semaphore.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(
                    "Interrupted while waiting for Ollama.", e
            );
        }

        try {
            return RagHttpRetry.execute("Ollama /api/embed", () -> doEmbed(texts));
        } finally {
            semaphore.release();
        }
    }

    private List<List<Float>> doEmbed(List<String> texts) {
        var request = client.method(HttpMethod.POST).uri("/api/embed").accept(MediaType.APPLICATION_JSON);

        var body = mapper.createObjectNode();

        body.put("model", config.model());
        body.put("keep_alive", config.keepAlive().toSeconds() + "s");
        body.put("truncate", false);
        body.set("input", mapper.valueToTree(texts));

        request.contentType(MediaType.APPLICATION_JSON).body(body);

        var response = request.retrieve().body(EmbedResponse.class);
        validateResponse(response, texts.size());

        return response.embeddings;
    }

    private void validateResponse(EmbedResponse response, int expectedCount) {
        if (response == null || response.embeddings() == null) {
            throw new IllegalStateException(
                    "Ollama returned empty embeddings."
            );
        }
        List<List<Float>> embeddings = response.embeddings();
        if (embeddings.size() != expectedCount) {
            throw new IllegalStateException(
                    "Expected " + expectedCount + " embeddings, but got " + embeddings.size()
            );
        }

        for (List<Float> embedding : embeddings) {
            if (embedding == null) {
                throw new IllegalStateException(
                        "Ollama embedding returned null."
                );
            }
            if (embedding.size() != config.dimensions()) {
                throw new IllegalStateException(
                        "Expected " + config.dimensions() + " vector components, but got " + embedding.size()
                );
            }
            for (Float f : embedding) {
                if (f == null || Float.isNaN(f) || Float.isInfinite(f)) {
                    throw new IllegalStateException(
                            "Vector components returned by Ollama contain `null`, `NaN`, or infinite values."
                    );
                }
            }
        }

    }
}
