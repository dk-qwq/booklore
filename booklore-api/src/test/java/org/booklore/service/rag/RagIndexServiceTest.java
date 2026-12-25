package org.booklore.service.rag;

import org.booklore.config.RagProperties;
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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class RagIndexServiceTest {
    private final BookFileRepository files = mock(BookFileRepository.class);
    private final RagIndexStateRepository states = mock(RagIndexStateRepository.class);
    private final RagIndexService service = indexService(RagTestProperties.gemini("test"));

    private RagIndexService indexService(RagProperties props) {
        return new RagIndexService(files, mock(BookRepository.class), states,
                mock(EpubChunkExtractor.class), mock(EmbeddingService.class), mock(QdrantChunkStore.class),
                new TransactionTemplate(mock(PlatformTransactionManager.class)), new ObjectMapper(), props, mock(BookSummaryService.class));
    }

    private String revision(RagProperties props) {
        var index = indexService(props);
        try {
            return index.loadSource(1L).revision();
        } finally {
            index.close();
        }
    }

    @Test
    void revisionTracksModelAndCapacityButIgnoresBatchSize() {
        var props = RagTestProperties.gemini("test");
        var e = props.embedding();
        var original = revision(props);
        var smallerBatch = new RagProperties.Embedding(e.provider(), e.model(), e.dimensions(), 4, 1, null, null, null);
        var otherModel = new RagProperties.Embedding(e.provider(), "other", e.dimensions(), 32, 1, null, null, null);
        assertEquals(original, revision(new RagProperties(smallerBatch, props.chunking(), props.qdrant(), props.splitter())));
        assertNotEquals(original, revision(new RagProperties(otherModel, props.chunking(), props.qdrant(), props.splitter())));
        assertNotEquals(original, revision(new RagProperties(e, new RagProperties.Chunking(512, 0), props.qdrant(), props.splitter())));
    }

    @TempDir Path dir;
    private Path path;

    @BeforeEach
    void setUp() throws IOException {
        path = Files.writeString(dir.resolve("book.epub"), "original");
        var book = BookEntity.builder().id(2L).library(LibraryEntity.builder().id(3L).build())
                .libraryPath(LibraryPathEntity.builder().path(dir.toString()).build()).build();
        var file = BookFileEntity.builder().id(1L).book(book).fileSubPath("").fileName("book.epub")
                .isBookFormat(true).bookType(BookFileType.EPUB).build();
        when(files.findById(1L)).thenReturn(Optional.of(file));
        var state = RagIndexStateEntity.builder().bookFileId(1L).bookId(2L).libraryId(3L)
                .activeRevision("A").activeFileHash(service.sha256(path)).status(RagIndexStatus.FAILED).build();
        when(states.findByBookFileId(1L)).thenReturn(Optional.of(state));
    }

    @Test
    void failedRebuildKeepsPublishedRevisionOnlyWhileContentMatches() throws IOException {
        assertEquals(Optional.of("A"), service.readyRevision(1L));
        Files.writeString(path, "replacement");
        assertTrue(service.readyRevision(1L).isEmpty());
    }

    @Test
    void missingFileIsUnavailableButIndexingStillFails() throws IOException {
        Files.delete(path);
        assertTrue(service.readyRevision(1L).isEmpty());
        assertThrows(IllegalStateException.class, () -> service.loadSource(1L));
    }

    @Test
    void missingDatabaseRowIsUnavailable() {
        when(files.findById(1L)).thenReturn(Optional.empty());
        assertTrue(service.readyRevision(1L).isEmpty());
    }

    @Test
    void repositoryFailurePropagates() {
        var failure = new IllegalStateException("repository unavailable");
        when(files.findById(1L)).thenThrow(failure);
        assertSame(failure, assertThrows(IllegalStateException.class, () -> service.readyRevision(1L)));
    }
}
