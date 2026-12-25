package org.booklore.service.rag;

import org.booklore.config.RagProperties;

import java.time.Duration;

final class RagTestProperties {
    private RagTestProperties() {}

    static final RagProperties.Splitter SPLITTER =
            new RagProperties.Splitter("python", "worker.py", Duration.ofSeconds(10));

    static RagProperties gemini(String collection) {
        return new RagProperties(
                new RagProperties.Embedding("gemini", "gemini-embedding-2", 768, 32, 1, null, null, null),
                new RagProperties.Chunking(768, 0), new RagProperties.Qdrant(collection), SPLITTER);
    }

    static RagProperties ollama(String url) {
        return new RagProperties(
                new RagProperties.Embedding("ollama", "qwen3-embedding:0.6b", 1024, 4, 2,
                        url, Duration.ofMinutes(30), Duration.ofSeconds(5)),
                new RagProperties.Chunking(768, 0), new RagProperties.Qdrant("test_ollama"), SPLITTER);
    }
}
