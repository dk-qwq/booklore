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
    private final GeminiEmbeddingService embeddings = mock(GeminiEmbeddingService.class);
    private final QdrantChunkStore store = mock(QdrantChunkStore.class);
    private final RagIndexService service = new RagIndexService(files, books, states, extractor, embeddings,
            store, new TransactionTemplate(mock(PlatformTransactionManager.class)), new ObjectMapper());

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
        when(embeddings.embedDocument("book.epub", "text")).thenReturn(List.of(1f));
        when(store.countChunks(eq(1L), anyString())).thenReturn(1L);
    }

    @AfterEach
    void shutdown() {
        service.close();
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
        verify(embeddings).embedDocument("book.epub", "text");
        verify(store).upsertChunks(any(), anyList(), eq(List.of(List.of(1f))));
    }

    @Test
    void writesFinalPartialBatch() {
        var chunks = IntStream.range(0, 33).mapToObj(i -> new EpubChunk(i, "text", null)).toList();
        when(extractor.extract(path)).thenReturn(chunks);
        when(store.countChunks(eq(1L), anyString())).thenReturn(33L);
        assertEquals(33, service.indexFile(1L));
        var order = inOrder(store);
        order.verify(store).upsertChunks(any(), eq(chunks.subList(0, 32)), argThat(v -> v.size() == 32));
        order.verify(store).upsertChunks(any(), eq(chunks.subList(32, 33)), argThat(v -> v.size() == 1));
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
        when(embeddings.embedDocument(anyString(), anyString())).thenThrow(error);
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
        verify(embeddings).embedDocument("book.epub", "text");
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
        verify(embeddings).embedDocument("book.epub", "text");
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
