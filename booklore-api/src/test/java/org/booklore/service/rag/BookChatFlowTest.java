package org.booklore.service.rag;

import org.booklore.config.security.service.AuthenticationService;
import org.booklore.controller.BookChatController;
import org.booklore.exception.GlobalExceptionHandler;
import org.booklore.model.dto.BookLoreUser;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.LibraryEntity;
import org.booklore.model.entity.LibraryPathEntity;
import org.booklore.model.entity.RagIndexStateEntity;
import org.booklore.model.enums.BookFileType;
import org.booklore.model.enums.RagIndexStatus;
import org.booklore.repository.BookRepository;
import org.booklore.repository.RagIndexStateRepository;
import org.booklore.service.restriction.ContentRestrictionService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

// Standalone MVC exercises controller, service and exception mapping, without the library access aspect.
class BookChatFlowTest {
    private static final String CHAT = "/api/v1/libraries/7/chat";
    private static final String SOURCE = CHAT + "/sources/{id}";
    private final QdrantChunkStore store = mock();
    private final RagIndexStateRepository states = mock();
    private final EmbeddingService embeddings = mock();
    private final DeepSeekChatClient model = mock();
    private final ContentRestrictionService restrictions = mock();
    private final UUID id = UUID.randomUUID();
    private MockMvc mvc;
    private RagIndexStateEntity state;
    private Path path;

    @BeforeEach
    void setup(@TempDir Path dir) throws Exception {
        var books = mock(BookRepository.class);
        var auth = mock(AuthenticationService.class);
        var user = mock(BookLoreUser.class);
        when(user.getId()).thenReturn(9L);
        when(user.getPermissions()).thenReturn(new BookLoreUser.UserPermissions());
        when(auth.getAuthenticatedUser()).thenReturn(user);
        var service = new BookChatService(store, states, embeddings, model, books, auth,
                restrictions, new TransactionTemplate(mock(PlatformTransactionManager.class)));
        mvc = MockMvcBuilders.standaloneSetup(new BookChatController(service))
                .setControllerAdvice(new GlobalExceptionHandler()).build();

        path = Files.writeString(dir.resolve("alice.epub"), "original file");
        var hash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(path)));
        var book = BookEntity.builder().id(42L).library(LibraryEntity.builder().id(7L).build())
                .libraryPath(LibraryPathEntity.builder().path(dir.toString()).build()).build();
        book.getBookFiles().add(BookFileEntity.builder().id(81L).book(book).fileSubPath("")
                .fileName("alice.epub").isBookFormat(true).bookType(BookFileType.EPUB).build());
        when(books.findAllWithMetadataByIds(Set.of(42L))).thenReturn(List.of(book));
        when(books.findBookByIdAndLibraryId(42L, 7L)).thenReturn(Optional.of(book));
        when(restrictions.applyRestrictions(anyList(), eq(9L))).thenAnswer(call -> call.getArgument(0));

        // State row, book and file have independent primary keys.
        state = RagIndexStateEntity.builder().id(123L).libraryId(7L).bookId(42L).bookFileId(81L)
                .activeFileHash(hash).activeRevision("v1").status(RagIndexStatus.READY).build();
        when(states.findByBookFileIdIn(Set.of(81L))).thenReturn(List.of(state));
        when(states.findByLibraryId(7L)).thenReturn(List.of(state));
        var locator = new EpubLocator(0, "ch1.xhtml", "Chapter I", 1, 0, 5, "watch", "", "");
        var chunk = new StoredChunk(id, 0, "watch", locator, 7, 42, 81, hash, "v1", 0);
        when(store.findChunk(7, id)).thenReturn(Optional.of(chunk));
        when(model.rewriteQuery("why", List.of())).thenReturn("rabbit");
        when(embeddings.embedQuery("rabbit")).thenReturn(List.of(1f));
        when(store.search(7, List.of(1f), 20)).thenReturn(List.of(new SearchHit(chunk, 1)));
        when(model.generateAnswer(eq("why"), eq(List.of()), anyList()))
                .thenReturn(new ModelAnswer("answer", List.of(1), false));
    }

    private ResultActions ask() throws Exception {
        return mvc.perform(post(CHAT).contentType(MediaType.APPLICATION_JSON).content("""
                {"question":"why"}
                """));
    }

    @Test
    void publishedFileProducesCitationWithDistinctIds() throws Exception {
        ask().andExpect(status().isOk()).andExpect(jsonPath("$.insufficientEvidence").value(false))
                .andExpect(jsonPath("$.citations[0].chunkId").value(id.toString()))
                .andExpect(jsonPath("$.citations[0].bookFileId").value(81));
    }

    @Test
    void returnsFullMultiParagraphSourceAfterShortPreview() throws Exception {
        var preview = "甲".repeat(399) + "📖";
        var text = preview + "\n\n白兔从马甲口袋里掏出怀表。";
        var locator = new EpubLocator(2, "two.xhtml", "第二章", 7, 0, preview.length(),
                "甲".repeat(40), "", "甲".repeat(40));
        var full = new StoredChunk(id, 4, text, locator, 7, 42, 81, state.getActiveFileHash(), "v1", 0);
        when(store.search(7, List.of(1f), 20)).thenReturn(List.of(new SearchHit(full, 1)));
        when(store.findChunk(7, id)).thenReturn(Optional.of(full));
        when(model.generateAnswer(eq("why"), eq(List.of()), anyList())).thenAnswer(call -> {
            List<Evidence> evidence = call.getArgument(2);
            assertEquals(List.of(full),
                    evidence.stream().map(Evidence::chunk).toList());
            return new ModelAnswer("怀表", List.of(1), false);
        });

        ask().andExpect(status().isOk()).andExpect(jsonPath("$.answer").value("怀表"))
                .andExpect(jsonPath("$.citations[0].chunkId").value(id.toString()))
                .andExpect(jsonPath("$.citations[0].excerpt").value(preview));
        mvc.perform(get(SOURCE, id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.chapterTitle").value("第二章"))
                .andExpect(jsonPath("$.locator.paragraphIndex").value(7))
                .andExpect(jsonPath("$.locator.endOffset").value(401))
                .andExpect(jsonPath("$.excerpt").value(text));
        state.setActiveRevision("v2");
        mvc.perform(get(SOURCE, id)).andExpect(status().isNotFound());
    }

    @Test
    void failedIndexCannotSupplyEvidenceEvenWhenOldVectorsStillExist() throws Exception {
        state.setStatus(RagIndexStatus.FAILED);
        ask().andExpect(status().isOk()).andExpect(jsonPath("$.insufficientEvidence").value(true))
                .andExpect(jsonPath("$.citations").isEmpty());
        verify(model, never()).generateAnswer(anyString(), anyList(), anyList());
        mvc.perform(get(SOURCE, id)).andExpect(status().isNotFound());
    }

    @Test
    void readableSourceReturnsLocator() throws Exception {
        mvc.perform(get(SOURCE, id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.locator.sectionHref").value("ch1.xhtml"))
                .andExpect(jsonPath("$.excerpt").value("watch"));
    }

    @Test
    void restrictedSourceIsHidden() throws Exception {
        when(restrictions.applyRestrictions(anyList(), eq(9L))).thenReturn(List.of());
        mvc.perform(get(SOURCE, id)).andExpect(status().isNotFound());
    }

    @Test
    void replacedFileInvalidatesSource() throws Exception {
        Files.writeString(path, "replacement");
        mvc.perform(get(SOURCE, id)).andExpect(status().isNotFound());
    }

    @Test
    void supersededRevisionIsHidden() throws Exception {
        state.setActiveRevision("v2");
        mvc.perform(get(SOURCE, id)).andExpect(status().isNotFound());
    }

    @Test
    void missingSourceReturnsNotFound() throws Exception {
        mvc.perform(get(SOURCE, UUID.randomUUID())).andExpect(status().isNotFound());
    }

    @Test
    void emptySearchSkipsAnswerGeneration() throws Exception {
        when(store.search(7, List.of(1f), 20)).thenReturn(List.of());
        ask().andExpect(status().isOk()).andExpect(jsonPath("$.insufficientEvidence").value(true))
                .andExpect(jsonPath("$.citations").isEmpty());
        verify(model, never()).generateAnswer(anyString(), anyList(), anyList());
    }

    @Test
    void firstIndexInProgressReturnsUnavailable() throws Exception {
        when(store.search(7, List.of(1f), 20)).thenReturn(List.of());
        state.setActiveRevision(null);
        state.setStatus(RagIndexStatus.INDEXING);
        ask().andExpect(status().isServiceUnavailable());
    }
}
