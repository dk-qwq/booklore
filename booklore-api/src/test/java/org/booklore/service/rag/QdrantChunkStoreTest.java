package org.booklore.service.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
    void rejectsInvalidBatchesBeforeContactingQdrant() {
        var store = new QdrantChunkStore(new JsonMapper(), "http://localhost:1", "unused", "");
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
            var store = new QdrantChunkStore(new JsonMapper(), URL, collection, "");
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
        var store = new QdrantChunkStore(new JsonMapper(), URL, collection, "");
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
            var expected = new StoredChunk(id, 128, last.text(), LOCATOR, 1, 42, 10, "hash", "a");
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
