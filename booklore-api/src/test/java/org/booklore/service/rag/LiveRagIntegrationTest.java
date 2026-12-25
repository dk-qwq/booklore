package org.booklore.service.rag;

import org.booklore.config.security.service.AuthenticationService;
import org.booklore.model.dto.BookLoreUser;
import org.booklore.model.dto.request.ChatRequest;
import org.booklore.model.dto.request.ChatTurn;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.LibraryEntity;
import org.booklore.model.entity.LibraryPathEntity;
import org.booklore.model.entity.RagIndexStateEntity;
import org.booklore.model.enums.BookFileType;
import org.booklore.repository.BookFileRepository;
import org.booklore.repository.BookRepository;
import org.booklore.repository.RagIndexStateRepository;
import org.booklore.service.restriction.ContentRestrictionService;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.json.JsonMapper;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

// Opt-in only: sends public-domain sample passages to paid model APIs.
@EnabledIfEnvironmentVariable(named = "RUN_LIVE_BOOKLORE_RAG", matches = "true")
@SpringJUnitConfig(classes = SplitterTestConfig.class, initializers = ConfigDataApplicationContextInitializer.class)
class LiveRagIntegrationTest {
    @Autowired TextChunkSplitter splitter;

    @Test
    void aliceQuestionWithLiveModelsAndVectorStore() throws Exception {
        var root = Path.of("..").toRealPath();
        var config = new Properties();
        try (var reader = Files.newBufferedReader(root.resolve("local/windows-dev/application-windows.properties"))) {
            config.load(reader);
        }
        var path = root.resolve("demo-books/11.epub");
        String collection = "booklore_live_" + UUID.randomUUID();
        var props = RagTestProperties.gemini(collection);
        var all = new EpubChunkExtractor(props, splitter).extract(path);
        var target = all.stream().filter(c -> c.text().contains("waistcoat-pocket") && c.text().contains("watch"))
                .findFirst().orElseThrow();
        var sample = new ArrayList<EpubChunk>();
        for (int i = 1; i <= 6; i++) {
            sample.add(all.get(i * all.size() / 7));
        }
        sample.add(target);
        System.out.printf("Extracted %d, sampled %d, target %d%n", all.size(), sample.size(), target.chunkIndex());
        var extractor = mock(EpubChunkExtractor.class);
        when(extractor.extract(path)).thenReturn(sample);
        var files = mock(BookFileRepository.class);
        var books = mock(BookRepository.class);
        var states = mock(RagIndexStateRepository.class);
        var book = BookEntity.builder().id(42L).library(LibraryEntity.builder().id(7L).build())
                .libraryPath(LibraryPathEntity.builder().path(path.getParent().toString()).build()).build();
        var file = BookFileEntity.builder().id(81L).book(book).fileSubPath("").fileName("11.epub")
                .isBookFormat(true).bookType(BookFileType.EPUB).build();
        book.getBookFiles().add(file);
        when(files.findById(81L)).thenReturn(Optional.of(file));
        when(books.findAllWithMetadataByIds(Set.of(42L))).thenReturn(List.of(book));
        var row = new AtomicReference<RagIndexStateEntity>();
        when(states.save(any(RagIndexStateEntity.class))).thenAnswer(call -> {
            row.set(call.getArgument(0));
            return row.get();
        });
        when(states.findByBookFileId(81L)).thenAnswer(call -> Optional.ofNullable(row.get()));
        when(states.findByBookFileIdIn(Set.of(81L))).thenAnswer(call -> List.of(row.get()));
        var auth = mock(AuthenticationService.class);
        var user = mock(BookLoreUser.class);
        when(user.getId()).thenReturn(9L);
        when(user.getPermissions()).thenReturn(new BookLoreUser.UserPermissions());
        when(auth.getAuthenticatedUser()).thenReturn(user);
        var restrictions = mock(ContentRestrictionService.class);
        when(restrictions.applyRestrictions(anyList(), eq(9L))).thenAnswer(call -> call.getArgument(0));
        var tx = new TransactionTemplate(mock(PlatformTransactionManager.class));
        var mapper = new JsonMapper();
        String url = "http://localhost:6333";
        var store = new QdrantChunkStore(mapper, props, url, "");
        var gemini = new GeminiEmbeddingService(props, config.getProperty("GOOGLE_API_KEY"));
        var deepseek = new DeepSeekChatClient(mapper, config.getProperty("DEEPSEEK_API_KEY"),
                config.getProperty("DEEPSEEK_MODEL"), "https://api.deepseek.com/chat/completions");
        // This citation test samples non-contiguous original IDs and indexes only those originals.
        var summaries = mock(BookSummaryService.class);
        when(summaries.expandWithSummaries(anyLong(), eq(sample), any())).thenReturn(sample);
        var index = new RagIndexService(files, books, states, extractor, gemini, store, tx, mapper, props, summaries);
        var chat = new BookChatService(store, states, gemini, deepseek, books, auth, restrictions, tx);
        try {
            System.out.println("Indexing into " + collection);
            assertEquals(sample.size(), index.indexFile(81L));
            assertFalse(index.indexIfChanged(81L));
            System.out.println("Indexed and verified unchanged file");
            var request = new ChatRequest();
            request.setQuestion("爱丽丝看到白兔从背心口袋里掏出什么？请用中文简短回答。");
            var response = chat.ask(7L, request);
            System.out.println("Answer: " + response.answer());
            assertFalse(response.insufficientEvidence());
            assertTrue(response.answer().contains("表"));
            var citation = response.citations().stream()
                    .filter(c -> c.chunkId().equals(store.chunkId(81L, row.get().getActiveRevision(), target.chunkIndex())))
                    .findFirst().orElseThrow();
            var source = chat.getSource(7L, citation.chunkId());
            assertEquals(target.text(), source.excerpt());
            assertEquals(target.locator().sectionHref(), source.locator().sectionHref());
            System.out.println("Verified source: " + source.locator());

            var previousQuestion = new ChatTurn();
            previousQuestion.setRole("user");
            previousQuestion.setContent(request.getQuestion());
            var previousAnswer = new ChatTurn();
            previousAnswer.setRole("assistant");
            previousAnswer.setContent(response.answer());
            var followUp = new ChatRequest();
            followUp.setHistory(List.of(previousQuestion, previousAnswer));
            followUp.setSourceIds(List.of(citation.chunkId()));
            followUp.setQuestion("它看完之后，爱丽丝跟着它进了什么地方？");
            var next = chat.ask(7L, followUp);
            System.out.println("Follow-up query: " + next.rewrittenQuery());
            System.out.println("Follow-up answer: " + next.answer());
            assertFalse(next.insufficientEvidence());
            assertTrue(next.answer().contains("洞"));
            assertTrue(next.citations().stream().anyMatch(c -> c.chunkId().equals(citation.chunkId())));

            var unknown = new ChatRequest();
            unknown.setQuestion("白兔的怀表上刻的出厂序列号具体是多少？");
            var missing = chat.ask(7L, unknown);
            System.out.println("Insufficient evidence: " + missing.answer());
            assertTrue(missing.insufficientEvidence());
            assertTrue(missing.citations().isEmpty());
        } finally {
            index.close();
            gemini.close();
            store.close();
            RestClient.create(url).delete().uri("/collections/" + collection).retrieve().toBodilessEntity();
        }
    }
}
