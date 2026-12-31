package org.booklore.service.rag;

import org.booklore.config.security.service.AuthenticationService;
import org.booklore.exception.APIException;
import org.booklore.config.security.aspect.LibraryAccessAspect;
import org.booklore.model.dto.Library;
import org.booklore.model.entity.UserContentRestrictionEntity;
import org.booklore.model.enums.ContentRestrictionMode;
import org.booklore.model.enums.ContentRestrictionType;
import org.booklore.repository.UserContentRestrictionRepository;
import org.booklore.repository.UserRepository;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;
import org.booklore.model.dto.BookLoreUser;
import org.booklore.model.entity.RagIndexStateEntity;
import org.booklore.model.enums.RagIndexStatus;
import org.booklore.repository.RagIndexStateRepository;
import org.booklore.service.restriction.ContentRestrictionService;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.data.jpa.repository.support.JpaRepositoryFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.orm.jpa.*;
import org.springframework.orm.jpa.persistenceunit.PersistenceManagedTypes;
import org.springframework.orm.jpa.vendor.HibernateJpaVendorAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import static org.mockito.Mockito.*;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named="R5_DB", matches="[0-9]+")
class PublicationIT extends RagIndexFixture {
    private static LocalContainerEntityManagerFactoryBean factory;
    private static RagIndexStateRepository db;
    private static TransactionTemplate tx;
    private static JdbcTemplate sql;
    private final List<RagIndexService> workers = new ArrayList<>();
    private final ObjectMapper json = new ObjectMapper();
    private final String collection = "r5_" + UUID.randomUUID().toString().replace("-", "");
    private final org.booklore.config.RagProperties props = RagTestProperties.gemini(collection);
    private final AtomicBoolean revoked = new AtomicBoolean();
    private final AtomicBoolean deny = new AtomicBoolean(), fail = new AtomicBoolean();
    private final AtomicInteger calls = new AtomicInteger();
    private final List<Float> vector = Collections.nCopies(768, 0.125f);
    private QdrantChunkStore q;
    private BookChatService chat;
    private RagIndexService index;
    private final CountDownLatch reached = new CountDownLatch(1), release = new CountDownLatch(1);
    private final AtomicBoolean pause = new AtomicBoolean();

    @BeforeAll static void open() throws Exception {
        var ds = new DriverManagerDataSource("jdbc:mariadb://127.0.0.1:" +
            Integer.parseInt(System.getenv("R5_DB")) + "/rag5", "rag5", System.getenv("R5_PASS"));
        sql = new JdbcTemplate(ds);
        var ddl = Path.of("src/main/resources/db/migration");
        sql.execute(Files.readString(ddl.resolve("V134__Create_rag_index_state_table.sql")));
        sql.execute(Files.readString(ddl.resolve("V135__Create_rag_summary_cache.sql")));
        factory = new LocalContainerEntityManagerFactoryBean();
        factory.setDataSource(ds);
        factory.setManagedTypes(PersistenceManagedTypes.of(RagIndexStateEntity.class.getName()));
        factory.setJpaVendorAdapter(new HibernateJpaVendorAdapter());
        factory.afterPropertiesSet();
        var emf = Objects.requireNonNull(factory.getObject());
        tx = new TransactionTemplate(new JpaTransactionManager(emf));
        db = new JpaRepositoryFactory(SharedEntityManagerCreator.createSharedEntityManager(emf))
            .getRepository(RagIndexStateRepository.class);
    }
    @AfterAll static void end() { if (factory != null) factory.destroy(); }
    private void edition(String label) throws Exception {
        var body = "<p>"+label+" The clock in the garden struck eleven, and the rabbit put away its watch.</p>";
        Files.copy(RagEpubFixture.write(dir,body,body+"<p>Two</p>",body+"<p>Three</p>"),path,
            StandardCopyOption.REPLACE_EXISTING);
    }
    private RagIndexService worker(int group, SummaryModel model) {
        var parser = new EpubChunkExtractor(props, (text,size,overlap) -> List.of(new TextSpan(0,text.length())));
        var w = new RagIndexService(files,books,db,parser,embeddings,q,tx,json,props,
            new BookSummaryService(model,group,1));
        workers.add(w);
        return w;
    }
    @BeforeEach void prepare() throws Exception {
        sql.update("DELETE FROM rag_index_state WHERE book_file_id=1");
        edition("edition-A");
        q = new QdrantChunkStore(json,props,"http://127.0.0.1:"+Integer.parseInt(System.getenv("R5_Q")),"");
        when(embeddings.embedDocuments(anyString(),anyList())).thenAnswer(c -> {
            calls.incrementAndGet();
            if (pause.getAndSet(false)) {
                reached.countDown();
                if (!release.await(8,TimeUnit.SECONDS)) throw new IllegalStateException("gate timeout");
            }
            if (fail.get()) throw new IllegalStateException("fixture offline");
            return Collections.nCopies(c.getArgument(1,List.class).size(),vector);
        });
        when(embeddings.embedQuery(anyString())).thenReturn(vector);
        var auth = mock(AuthenticationService.class);
        var user = mock(BookLoreUser.class);
        when(auth.getAuthenticatedUser()).thenReturn(user);
        when(user.getId()).thenReturn(9L);
        when(user.getPermissions()).thenReturn(new BookLoreUser.UserPermissions());
        when(user.getAssignedLibraries()).thenAnswer(c -> revoked.get()?List.of():List.of(Library.builder().id(3L).build()));
        var repo = mock(UserContentRestrictionRepository.class);
        var rule = UserContentRestrictionEntity.builder().restrictionType(ContentRestrictionType.TAG)
            .mode(ContentRestrictionMode.ALLOW_ONLY).value("required-tag").build();
        when(repo.findByUserId(9L)).thenAnswer(c -> deny.get()?List.of(rule):List.of());
        var restrictions = new ContentRestrictionService(repo,mock(UserRepository.class));
        when(books.findAllWithMetadataByIds(Set.of(2L))).thenReturn(List.of(book));
        chat = new BookChatService(q,db,embeddings,mock(DeepSeekChatClient.class),books,auth,restrictions,tx);
        var proxy = new AspectJProxyFactory(chat);
        proxy.addAspect(new LibraryAccessAspect(auth));
        chat = proxy.getProxy();
        index = worker(2, texts -> "synthetic "+texts.getFirst());
    }
    @AfterEach void cleanup() throws Exception {
        release.countDown();
        workers.forEach(RagIndexService::close);
        if (q != null) q.close();
    }
    RagIndexStateEntity row() { return db.findByBookFileId(1L).orElseThrow(); }
    UUID point(String revision) { return q.chunkId(1L,revision,0); }
    void hidden(UUID id) {
        assertEquals(404,assertThrows(APIException.class,()->chat.getSource(3L,id)).getStatus().value());
    }

    @Test void failRestoreSwitchAndAcl() throws Exception {
        var a = Files.readAllBytes(path);
        assertEquals(5,index.indexFile(1));
        var revA=row().getActiveRevision();
        var old=point(revA);
        assertTrue(chat.getSource(3,old).excerpt().contains("edition-A"));
        revoked.set(true);
        assertEquals(403,assertThrows(APIException.class,()->chat.getSource(3L,old)).getStatus().value());
        revoked.set(false);
        deny.set(true);
        hidden(old);
        assertTrue(chat.retrieveEvidence(3,"why","why",List.of(old)).isEmpty());
        deny.set(false);
        assertFalse(chat.retrieveEvidence(3,"why","why",List.of(old)).isEmpty());
        edition("edition-B");
        var b=Files.readAllBytes(path);
        fail.set(true);
        assertEquals("fixture offline",assertThrows(IllegalStateException.class,()->index.indexFile(1)).getMessage());
        assertEquals(RagIndexStatus.FAILED,row().getStatus());
        assertEquals(revA,row().getActiveRevision());
        assertNull(row().getPendingRevision());
        assertTrue(q.findChunk(3,old).isPresent());
        hidden(old);
        Files.write(path,a);
        hidden(old);
        int before=calls.get();
        fail.set(false);
        assertTrue(index.indexIfChanged(1));
        assertEquals(before,calls.get());
        assertEquals(RagIndexStatus.READY,row().getStatus());
        assertTrue(chat.getSource(3,old).excerpt().contains("edition-A"));
        Files.write(path,b);
        hidden(old);
        index.indexFile(1);
        String revB=row().getActiveRevision();
        assertNotEquals(revA,revB);
        assertEquals(Set.of(revB),q.listRevisions(1));
        hidden(old);
        assertTrue(chat.getSource(3,point(revB)).excerpt().contains("edition-B"));
    }

    @Test void recipeInvalidation() {
        index.indexFile(1);
        var original=row().getActiveRevision();
        var changed=worker(3, texts->"new "+texts.getFirst());
        assertTrue(changed.indexIfChanged(1),"group size change must rebuild");
        var next=row().getActiveRevision();
        assertNotEquals(original,next);
        assertEquals(4,row().getChunkCount());
        assertEquals(Set.of(next),q.listRevisions(1));
        hidden(point(original));
        assertTrue(chat.getSource(3,point(next)).excerpt().contains("edition-A"));
        var m1=worker(3,new DeepSeekSummaryModel(json,sql,"","local-a","http://127.0.0.1:1"));
        var m2=worker(3,new DeepSeekSummaryModel(json,sql,"","local-b","http://127.0.0.1:1"));
        assertNotEquals(m1.loadSource(1).revision(),m2.loadSource(1).revision());
    }

    @Test void modelChangeSwitchesRecipeAndCacheOnLocalStub() throws Exception {
        var count = new AtomicInteger();
        var http = com.sun.net.httpserver.HttpServer.create(new java.net.InetSocketAddress("127.0.0.1",0),0);
        http.createContext("/", exchange -> {
            try (exchange) {
                count.incrementAndGet();
                var request = json.readTree(exchange.getRequestBody().readAllBytes());
                String value = request.path("model").asString() + " fixed summary";
                byte[] body = json.writeValueAsBytes(Map.of("choices",List.of(Map.of(
                    "message",Map.of("content",value),"finish_reason","stop"))));
                exchange.getResponseHeaders().add("Content-Type","application/json");
                exchange.sendResponseHeaders(200,body.length);
                exchange.getResponseBody().write(body);
            }
        });
        http.start();
        try {
            var local = "http://127.0.0.1:"+http.getAddress().getPort()+"/";
            var first = worker(3,new DeepSeekSummaryModel(json,sql,"fixture","mock-v1",local));
            var second = worker(3,new DeepSeekSummaryModel(json,sql,"fixture","mock-v2",local));
            assertEquals(4,first.indexFile(1));
            String old = row().getActiveRevision();
            assertEquals(4,second.indexFile(1));
            String next = row().getActiveRevision();
            assertNotEquals(old,next);
            assertEquals("mock-v2 fixed summary",q.findChunk(3,q.chunkId(1,next,3)).orElseThrow().text());
            hidden(point(old));
            assertEquals(2,sql.queryForObject("SELECT COUNT(*) FROM rag_summary_cache WHERE book_file_id=1",Integer.class));
            assertEquals(4,first.indexFile(1));
            assertEquals(old,row().getActiveRevision());
            assertEquals("mock-v1 fixed summary",q.findChunk(3,q.chunkId(1,old,3)).orElseThrow().text());
            assertEquals(2,count.get(),"rollback must hit the V135 cache");
            assertEquals(Set.of(old),q.listRevisions(1));
        } finally { http.stop(0); }
    }

    @Test void independentWorkerLateWriteCannotPublishButLeavesPoints() throws Exception {
        pause.set(true);
        var a=index.loadSource(1);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            var late=pool.submit(()->index.indexFile(1));
            assertTrue(reached.await(5,TimeUnit.SECONDS));
            edition("edition-B");
            var newer=worker(2, texts -> "synthetic "+texts.getFirst());
            newer.indexFile(1);
            var b=row().getActiveRevision();
            release.countDown();
            assertInstanceOf(IllegalStateException.class,assertThrows(ExecutionException.class,
                ()->late.get(5,TimeUnit.SECONDS)).getCause());
            assertEquals(b,row().getActiveRevision());
            assertEquals(RagIndexStatus.READY,row().getStatus());
            assertEquals(Set.of(a.revision(),b),q.listRevisions(1));
            hidden(point(a.revision()));
            assertTrue(chat.getSource(3,point(b)).excerpt().contains("edition-B"));
            var hits=chat.retrieveEvidence(3,"why","why",List.of(point(a.revision())));
            assertFalse(hits.isEmpty());
            assertTrue(hits.stream().allMatch(x->x.chunk().revision().equals(b)));
            assertFalse(newer.indexIfChanged(1));
            assertEquals(2,q.listRevisions(1).size(),"cleanup memoized");
            assertFalse(worker(2,texts->"synthetic "+texts.getFirst()).indexIfChanged(1));
            assertEquals(Set.of(b),q.listRevisions(1));
        }
    }

    @Test void concurrentRemovalMustLeaveNoOrphans() throws Exception {
        pause.set(true);
        var a=index.loadSource(1);
        try(var pool=Executors.newVirtualThreadPerTaskExecutor()){
            var late=pool.submit(()->index.indexFile(1));
            assertTrue(reached.await(5,TimeUnit.SECONDS));
            when(files.findById(1L)).thenReturn(Optional.empty());
            var entered=new CountDownLatch(1);
            var remove=pool.submit(()->{
                entered.countDown();
                ReflectionTestUtils.invokeMethod(index,"removeFileIndex",1L);
            });
            assertTrue(entered.await(2,TimeUnit.SECONDS));
            try { remove.get(1,TimeUnit.SECONDS); } catch (TimeoutException waitingForWriter) { }
            release.countDown();
            remove.get(5,TimeUnit.SECONDS);
            assertInstanceOf(IllegalStateException.class,assertThrows(ExecutionException.class,
                ()->late.get(5,TimeUnit.SECONDS)).getCause());
            assertTrue(db.findByBookFileId(1L).isEmpty());
            hidden(point(a.revision()));
            assertEquals(0,q.countChunks(1L,a.revision()),"late orphan points");
        }
    }
}
