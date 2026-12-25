package org.booklore.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;
import java.time.Duration;

@ConfigurationProperties(prefix = "rag")
public record RagProperties(
        Embedding embedding, Chunking chunking, Qdrant qdrant, Splitter splitter
) {

    public RagProperties {
        if (embedding == null) {
            throw new IllegalStateException("rag.embedding must not be null");
        }
        if (chunking == null) {
            throw new IllegalStateException("rag.chunking must not be null");
        }
        if (qdrant == null) {
            throw new IllegalStateException("rag.qdrant must not be null");
        }
    }

    public record Embedding(
            String provider,
            String model,
            int dimensions,
            int batchSize,
            int concurrency,
            String baseUrl,
            Duration keepAlive,
            Duration timeout
    ) {
        public Embedding {
            if (!(dimensions > 0)) {
                throw new IllegalStateException("dimensions must be positive");
            }
            if (!(concurrency > 0)) {
                throw new IllegalStateException("concurrency must be positive");
            }
            if (!(batchSize > 0)) {
                throw new IllegalStateException("batchSize must be positive");
            }
        }
    }

    public record Chunking(int chunkSize, int overlap) {
        public Chunking {
            if (!(chunkSize > 0)) {
                throw new IllegalStateException("chunkSize must be positive");
            }
            if (overlap < 0) {
                throw new IllegalStateException("overlap must be non-negative");
            }
            if (overlap >= chunkSize) {
                throw new IllegalStateException("overlap must be less than chunkSize");
            }
        }
    }

    public record Qdrant(String collection) {
    }

    public record Splitter(
            String python, String script, Duration timeout
    ) {
    }
}
