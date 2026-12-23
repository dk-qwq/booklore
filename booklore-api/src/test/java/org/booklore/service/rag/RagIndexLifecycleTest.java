package org.booklore.service.rag;

import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.LibraryEntity;
import org.booklore.model.entity.LibraryPathEntity;
import org.booklore.model.entity.RagIndexStateEntity;
import org.booklore.model.enums.BookFileType;
import org.booklore.model.enums.RagIndexStatus;
import org.booklore.repository.BookFileRepository;
import org.booklore.repository.BookRepository;
import org.booklore.repository.RagIndexStateRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagIndexLifecycleTest {
    private final BookFileRepository files = mock(BookFileRepository.class);
    private final BookRepository books = mock(BookRepository.class);
    private final RagIndexStateRepository states = mock(RagIndexStateRepository.class);
    private final EpubChunkExtractor extractor = mock(EpubChunkExtractor.class);
    private final EmbeddingService embeddings = mock(EmbeddingService.class);
    private final QdrantChunkStore store = mock(QdrantChunkStore.class);
    private final RagIndexService service = new RagIndexService(files, books, states, extractor, embeddings,
            store, new TransactionTemplate(mock(PlatformTransactionManager.class)), new ObjectMapper(),
            RagTestProperties.ollama("http://localhost:1"));

    private final Map<Long, RagIndexStateEntity> rows = new ConcurrentHashMap<>();
    @TempDir Path dir;
    private Path path;
    private BookEntity book;

    @BeforeEach
    void setUp() throws IOException {
        path = Files.writeString(dir.resolve("book.epub"), "original");
        book = BookEntity.builder().id(2L).library(LibraryEntity.builder().id(3L).build())
                .libraryPath(LibraryPathEntity.builder().path(dir.toString()).build()).build();
        var file = BookFileEntity.builder().id(1L).book(book).fileSubPath("").fileName("book.epub")
                .isBookFormat(true).bookType(BookFileType.EPUB).build();
        book.getBookFiles().add(file);
        when(files.findById(1L)).thenReturn(Optional.of(file));
        when(books.findByIdWithBookFiles(2L)).thenReturn(Optional.of(book));
        when(states.findByBookFileId(anyLong())).thenAnswer(call ->
                Optional.ofNullable(rows.get(call.getArgument(0, Long.class))));
        when(states.save(any(RagIndexStateEntity.class))).thenAnswer(call -> {
            RagIndexStateEntity state = call.getArgument(0);
            state.setId(state.getBookFileId());
            rows.put(state.getBookFileId(), state);
            return state;
        });
        when(states.findAll()).thenAnswer(call -> List.copyOf(rows.values()));
        doAnswer(call -> {
            rows.remove(call.getArgument(0, Long.class));
            return null;
        }).when(states).deleteByBookFileId(anyLong());
        when(extractor.extract(path)).thenReturn(List.of(new EpubChunk(0, "text", null)));
        when(embeddings.embedDocuments("book.epub", List.of("text"))).thenReturn(List.of(List.of(1f)));
        when(store.countChunks(eq(1L), anyString())).thenReturn(1L);
    }

    @AfterEach
    void shutdown() {
        service.close();
    }

    @Test
    void snapshotSeparatesOldRowsFromThisRunAndCountsOnlyAcknowledgedBatches() throws IOException {
        Path snapshot = dir.resolve("progress.json");
        var mapper = new ObjectMapper();
        ReflectionTestUtils.setField(service, "progressFile", snapshot.toString());
        rows.put(2L, RagIndexStateEntity.builder().bookFileId(2L).status(RagIndexStatus.FAILED).build());
        rows.put(3L, RagIndexStateEntity.builder().bookFileId(3L).status(RagIndexStatus.INDEXING).build());
        when(files.findAllBookFileIdsByType(BookFileType.EPUB)).thenReturn(List.of(1L, 2L, 3L));
        when(extractor.extract(path)).thenReturn(IntStream.range(0, 5)
                .mapToObj(i -> new EpubChunk(i, "text", null)).toList());
        when(store.countChunks(eq(1L), anyString())).thenReturn(5L);
        when(embeddings.embedDocuments(eq("book.epub"), anyList())).thenAnswer(call -> {
            RagHttpRetry.ON_RETRY.get().run();
            return List.of(List.of(1f));
        });
        var observed = new java.util.concurrent.CopyOnWriteArrayList<tools.jackson.databind.JsonNode>();
        doAnswer(invocation -> {
            observed.add(mapper.readTree(Files.readAllBytes(snapshot)));
            return null;
        }).when(store).upsertChunks(any(), anyList(), anyList());
        service.syncAll();
        service.close();
        assertEquals(2, observed.size());
        var first = observed.getFirst();
        assertEquals(1, first.required("fileId").asInt());
        assertEquals(5, first.required("totalChunks").asInt());
        assertEquals(0, first.required("chunks").asInt());
        assertEquals(1, first.required("previousFailures").asInt());
        assertEquals(1, first.required("interrupted").asInt());
        assertEquals(4, observed.getLast().required("chunks").asInt());
        var done = mapper.readTree(Files.readAllBytes(snapshot));
        assertEquals("COMPLETE", done.required("phase").asString());
        assertEquals(2, done.required("retries").asInt());
        assertFalse(done.has("fileId"));
        assertEquals(1, done.required("changed").asInt());
        assertEquals(2, done.required("failed").asInt());
        assertEquals("[2,3]", done.required("failedIds").toString());
        assertEquals(0, done.required("previousFailures").asInt());
        assertEquals(0, done.required("interrupted").asInt());
    }

    @Test
    void missingMonitorDirectoryDoesNotPreventPublication() {
        ReflectionTestUtils.setField(service, "progressFile", dir.resolve("missing/progress.json").toString());
        when(files.findAllBookFileIdsByType(BookFileType.EPUB)).thenReturn(List.of(1L));
        service.syncAll();
        service.close();
        assertEquals(RagIndexStatus.READY, rows.get(1L).getStatus());
    }

    @Test
    void singleFileModeSkipsOtherFilesAndPreservesTheirIndexes() {
        ReflectionTestUtils.setField(service, "onlyBookFileId", 1L);
        rows.put(99L, RagIndexStateEntity.builder().bookFileId(99L).activeRevision("existing").build());
        when(files.findAllBookFileIdsByType(BookFileType.EPUB)).thenReturn(List.of(1L, 2L));
        service.syncAll();
        service.close();
        assertEquals(RagIndexStatus.READY, rows.get(1L).getStatus());
        assertEquals("existing", rows.get(99L).getActiveRevision());
        verify(files, never()).findById(2L);
        verify(store, never()).deleteBookFile(anyLong());
    }

    @Test
    void publishesOnceAndSkipsUnchangedFile() {
        assertEquals(1, service.indexFile(1L));
        var state = rows.get(1L);
        assertEquals(RagIndexStatus.READY, state.getStatus());
        assertEquals(service.loadSource(1L).revision(), state.getActiveRevision());
        assertNull(state.getPendingRevision());
        assertEquals(1, state.getChunkCount());
        assertFalse(service.indexIfChanged(1L));
        verify(embeddings).embedDocuments("book.epub", List.of("text"));
        verify(store).upsertChunks(any(), anyList(), eq(List.of(List.of(1f))));
    }

    @Test
    void overlapsTwoEmbeddingRequestsAndWritesInOrderIncludingPartialBatch() {
        var chunks = IntStream.range(0, 9).mapToObj(i -> new EpubChunk(i, "text" + i, null)).toList();
        when(extractor.extract(path)).thenReturn(chunks);
        when(store.countChunks(eq(1L), anyString())).thenReturn(9L);
        var firstPair = new java.util.concurrent.CyclicBarrier(2);
        when(embeddings.embedDocuments(eq("book.epub"), anyList())).thenAnswer(call -> {
            var texts = call.<List<String>>getArgument(1);
            if (texts.size() == 4) firstPair.await(5, java.util.concurrent.TimeUnit.SECONDS);
            return texts.stream().map(t -> List.of(Float.valueOf(t.substring(4)))).toList();
        });
        assertEquals(9, service.indexFile(1L));
        var order = inOrder(embeddings, store);
        for (int start : List.of(0, 4, 8)) {
            var batch = chunks.subList(start, Math.min(start + 4, 9));
            verify(embeddings).embedDocuments("book.epub", batch.stream().map(EpubChunk::text).toList());
            var vectors = batch.stream().map(c -> List.of((float) c.chunkIndex())).toList();
            order.verify(store).upsertChunks(any(), eq(batch), eq(vectors));
        }
        verifyNoMoreInteractions(embeddings);
    }

    @Test
    void failedFinalBatchDoesNotPublishPartialIndex() {
        var chunks = IntStream.range(0, 5).mapToObj(i -> new EpubChunk(i, "text", null)).toList();
        when(extractor.extract(path)).thenReturn(chunks);
        when(embeddings.embedDocuments("book.epub", java.util.Collections.nCopies(4, "text")))
                .thenReturn(java.util.Collections.nCopies(4, List.of(1f)));
        var error = new IllegalStateException("last batch failed");
        when(embeddings.embedDocuments("book.epub", List.of("text"))).thenThrow(error);
        assertSame(error, assertThrows(IllegalStateException.class, () -> service.indexFile(1L)));
        verify(store).upsertChunks(any(), eq(chunks.subList(0, 4)), anyList());
        assertNull(rows.get(1L).getActiveRevision());
        assertEquals(RagIndexStatus.FAILED, rows.get(1L).getStatus());
    }

    @Test
    void changedContentPublishesNewRevisionAndOnlyDeletesOldOne() throws IOException {
        service.indexFile(1L);
        var old = rows.get(1L).getActiveRevision();
        Files.writeString(path, "new");
        var current = service.loadSource(1L).revision();
        when(store.listRevisions(1L)).thenReturn(Set.of(old, current));
        assertTrue(service.indexIfChanged(1L));
        assertEquals(current, rows.get(1L).getActiveRevision());
        verify(store).deleteRevision(1L, old);
        verify(store, never()).deleteRevision(1L, current);
    }

    @Test
    void incompleteVectorCountTriggersRepair() {
        service.indexFile(1L);
        when(store.countChunks(eq(1L), anyString())).thenReturn(0L, 1L);
        assertTrue(service.indexIfChanged(1L));
        verify(store, times(2)).upsertChunks(any(), anyList(), anyList());
    }

    @Test
    void countMismatchPreventsFirstPublication() {
        when(store.countChunks(eq(1L), anyString())).thenReturn(0L);
        assertThrows(IllegalStateException.class, () -> service.indexFile(1L));
        assertEquals(RagIndexStatus.FAILED, rows.get(1L).getStatus());
        assertNull(rows.get(1L).getActiveRevision());
        assertNull(rows.get(1L).getPendingRevision());
    }

    @Test
    void embeddingFailurePreservesPreviousPublicationAndOriginalError() throws IOException {
        service.indexFile(1L);
        var previous = rows.get(1L).getActiveRevision();
        Files.writeString(path, "changed");
        var error = new IllegalStateException("quota");
        when(embeddings.embedDocuments(anyString(), anyList())).thenThrow(error);
        assertSame(error, assertThrows(IllegalStateException.class, () -> service.indexFile(1L)));
        var state = rows.get(1L);
        assertEquals(RagIndexStatus.FAILED, state.getStatus());
        assertEquals(previous, state.getActiveRevision());
        assertEquals("quota", state.getFailureReason());
        assertNull(state.getPendingRevision());
        assertTrue(service.readyRevision(1L).isEmpty());
    }

    @Test
    void rejectsFileChangedDuringUpload() {
        doAnswer(call -> {
            Files.writeString(path, "changed during indexing");
            return null;
        }).when(store).upsertChunks(any(), anyList(), anyList());
        var error = assertThrows(IllegalStateException.class, () -> service.indexFile(1L));
        assertEquals("Source changed during indexing", error.getMessage());
        assertNull(rows.get(1L).getActiveRevision());
        assertEquals(RagIndexStatus.FAILED, rows.get(1L).getStatus());
    }

    @Test
    void fullScanRetriesOldRevisionCleanupWithoutRebuilding() {
        when(store.listRevisions(1L)).thenReturn(Set.of("old"));
        doThrow(new IllegalStateException("offline")).doNothing().when(store).deleteRevision(1L, "old");
        assertEquals(1, service.indexFile(1L));
        assertEquals(RagIndexStatus.READY, rows.get(1L).getStatus());
        when(files.findAllBookFileIdsByType(BookFileType.EPUB)).thenReturn(List.of(1L));
        service.syncAll();
        service.close();
        verify(store, times(2)).countChunks(1L, rows.get(1L).getActiveRevision());
        verify(embeddings).embedDocuments("book.epub", List.of("text"));
        verify(store, times(2)).deleteRevision(1L, "old");
    }

    @Test
    void repeatedCleanupFailuresKeepReadyAndStopRetryingAfterSuccess() {
        when(store.listRevisions(1L)).thenReturn(Set.of("old"));
        doThrow(new IllegalStateException("offline"))
                .doThrow(new IllegalStateException("still offline"))
                .doNothing().when(store).deleteRevision(1L, "old");

        assertEquals(1, service.indexFile(1L));
        assertFalse(service.indexIfChanged(1L));
        assertEquals(RagIndexStatus.READY, rows.get(1L).getStatus());
        assertFalse(service.indexIfChanged(1L));
        assertFalse(service.indexIfChanged(1L));

        verify(store, times(3)).listRevisions(1L);
        verify(store, times(3)).deleteRevision(1L, "old");
        verify(embeddings).embedDocuments("book.epub", List.of("text"));
    }

    @Test
    void deletionClearsVectorsBeforeRemovingRow() {
        service.indexFile(1L);
        when(files.findById(1L)).thenReturn(Optional.empty());
        service.scheduleRemoval(1L);
        service.close();
        var order = inOrder(store, states);
        order.verify(store).deleteBookFile(1L);
        order.verify(states).deleteByBookFileId(1L);
        assertFalse(rows.containsKey(1L));
    }

    @Test
    void failedDeletionLeavesRetryableState() {
        service.indexFile(1L);
        when(files.findById(1L)).thenReturn(Optional.empty());
        doThrow(new IllegalStateException("offline")).when(store).deleteBookFile(1L);
        service.scheduleRemoval(1L);
        service.close();
        var state = rows.get(1L);
        assertEquals(RagIndexStatus.DELETING, state.getStatus());
        assertNull(state.getActiveRevision());
        assertNull(state.getActiveFileHash());
        verify(states, never()).deleteByBookFileId(1L);
    }

    @Test
    void fullScanRetriesFailedDeletion() {
        service.indexFile(1L);
        when(files.findById(1L)).thenReturn(Optional.empty());
        doThrow(new IllegalStateException("offline")).doNothing().when(store).deleteBookFile(1L);
        service.scheduleRemoval(1L);
        service.syncAll();
        service.close();
        verify(store, times(2)).deleteBookFile(1L);
        assertFalse(rows.containsKey(1L));
    }

    @Test
    void libraryRemovalReindexesMovedFile() {
        service.indexFile(1L);
        when(states.findByLibraryId(3L)).thenReturn(List.of(rows.get(1L)));
        book.setLibrary(LibraryEntity.builder().id(4L).build());
        service.removeLibrary(3L);
        service.close();
        assertEquals(4L, rows.get(1L).getLibraryId());
        assertEquals(RagIndexStatus.READY, rows.get(1L).getStatus());
        verify(store, never()).deleteBookFile(anyLong());
    }

    @Test
    void fullScanRetainsSoftDeletedIndexButHidesItUntilRestoration() {
        service.indexFile(1L);
        var revision = rows.get(1L).getActiveRevision();
        book.setDeleted(true);
        when(files.findAllBookFileIdsByType(BookFileType.EPUB)).thenReturn(List.of());
        service.syncAll();
        service.close();
        verify(states).findAll();
        verify(store, never()).deleteBookFile(1L);
        assertEquals(revision, rows.get(1L).getActiveRevision());
        assertTrue(service.readyRevision(1L).isEmpty());
        book.setDeleted(false);
        assertEquals(Optional.of(revision), service.readyRevision(1L));
    }

    @Test
    void restoredFileSurvivesStaleRemovalRequest() {
        service.scheduleRemoval(1L);
        service.close();
        verify(store, never()).deleteBookFile(anyLong());
        assertEquals(RagIndexStatus.READY, rows.get(1L).getStatus());
    }

    @Test
    void fullScanContinuesAfterMissingFile() {
        when(files.findAllBookFileIdsByType(BookFileType.EPUB)).thenReturn(List.of(99L, 1L));
        service.syncAll();
        service.close();
        assertEquals(RagIndexStatus.READY, rows.get(1L).getStatus());
        verify(files).findById(99L);
    }

    @Test
    void libraryScanContinuesAfterBookQueryFails() {
        when(books.findBookIdsByLibraryId(3L)).thenReturn(new java.util.LinkedHashSet<>(List.of(99L, 2L)));
        when(books.findByIdWithBookFiles(99L)).thenThrow(new IllegalStateException("query failed"));
        service.syncLibrary(3L);
        service.close();
        verify(books).findByIdWithBookFiles(99L);
        assertEquals(RagIndexStatus.READY, rows.get(1L).getStatus());
    }
}
