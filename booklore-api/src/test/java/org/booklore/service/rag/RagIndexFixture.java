package org.booklore.service.rag;

import org.booklore.config.RagProperties;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.LibraryEntity;
import org.booklore.model.entity.LibraryPathEntity;
import org.booklore.model.entity.RagIndexStateEntity;
import org.booklore.model.enums.BookFileType;
import org.booklore.repository.BookFileRepository;
import org.booklore.repository.BookRepository;
import org.booklore.repository.RagIndexStateRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.Mockito.*;

abstract class RagIndexFixture {
    final BookFileRepository files = mock(BookFileRepository.class);
    final BookRepository books = mock(BookRepository.class);
    final RagIndexStateRepository states = mock(RagIndexStateRepository.class);
    final EpubChunkExtractor extractor = mock(EpubChunkExtractor.class);
    final EmbeddingService embeddings = mock(EmbeddingService.class);
    final QdrantChunkStore store = mock(QdrantChunkStore.class);
    final BookSummaryService summaries = mock(BookSummaryService.class);
    final RagIndexService service = indexService(RagTestProperties.ollama("http://localhost:1"));

    final RagIndexService indexService(RagProperties props) {
        return new RagIndexService(files, books, states, extractor, embeddings, store,
                new TransactionTemplate(mock(PlatformTransactionManager.class)), new ObjectMapper(), props, summaries);
    }

    final Map<Long, RagIndexStateEntity> rows = new ConcurrentHashMap<>();
    @TempDir Path dir;
    Path path;
    BookEntity book;

    @BeforeEach
    void setUp() throws IOException {
        // Lifecycle tests supply the exact chunks they expect to be indexed.
        when(summaries.expandWithSummaries(anyLong(), anyList(), any())).thenAnswer(call -> call.getArgument(1));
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
}
