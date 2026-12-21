package org.booklore.service.rag;

import jakarta.transaction.Transactional;
import lombok.RequiredArgsConstructor;
import org.booklore.config.security.annotation.CheckLibraryAccess;
import org.booklore.config.security.service.AuthenticationService;
import org.booklore.exception.APIException;
import org.booklore.model.dto.ChatResponse;
import org.booklore.model.dto.Citation;
import org.booklore.model.dto.SourceLocator;
import org.booklore.model.dto.SourceResponse;
import org.booklore.model.dto.request.ChatRequest;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.RagIndexStateEntity;
import org.booklore.model.enums.BookFileType;
import org.booklore.model.enums.RagIndexStatus;
import org.booklore.repository.BookRepository;
import org.booklore.repository.RagIndexStateRepository;
import org.booklore.service.restriction.ContentRestrictionService;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.DigestInputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class BookChatService {
    private final QdrantChunkStore chunkStore;
    private final RagIndexStateRepository stateRepository;
    private final GeminiEmbeddingService embeddingService;
    private final DeepSeekChatClient chatClient;
    private final BookRepository bookRepository;
    private final AuthenticationService authenticationService;
    private final ContentRestrictionService restrictionService;
    private final TransactionTemplate transactions;

    private static final int MAX_EVIDENCE = 6;
    private static final Pattern QUOTE = Pattern.compile("“([^”]+)”|\"([^\"]+)\"");

    @CheckLibraryAccess(libraryIdParam = "libraryId")
    public ChatResponse ask(long libraryId, ChatRequest request) {
        String question = request.getQuestion().strip();
        var all = request.getHistory();
        var history = all.subList(Math.max(0, all.size() - 6), all.size());

        String query = chatClient.rewriteQuery(question, history);
        if (query == null || query.isEmpty()) {
            query = question;
        }
        query = query.strip();

        var evidence = retrieveEvidence(libraryId, question, query, request.getSourceIds());
        if (evidence.isEmpty()) {
            var state = stateRepository.findByLibraryId(libraryId);
            boolean building = state.stream()
                    .anyMatch(s -> s.getStatus() == RagIndexStatus.INDEXING);
            boolean published = state.stream()
                    .anyMatch(s -> s.getActiveRevision() != null);
            if (building && !published) {
                throw new APIException(
                        "The library is being indexed; please try again later.",
                        HttpStatus.SERVICE_UNAVAILABLE
                );
            }
            return new ChatResponse(
                    "在这个书库里没有找到足够的依据。",
                    true,
                    List.of(),
                    query
            );
        }

        ModelAnswer answer = chatClient.generateAnswer(question, history, evidence);
        return buildResponse(answer, evidence, query);
    }

    public List<Evidence> retrieveEvidence(long libraryId,
                                           String question, String query, List<UUID> priorIds) {
        List<StoredChunk> candidates = new ArrayList<>();

        var matcher = QUOTE.matcher(question);
        if (matcher.find()) {
            String quote = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
            candidates.addAll(chunkStore.findQuote(libraryId, quote, 20));
        }

        for (UUID id : priorIds.stream().distinct().limit(2).toList()) {
            chunkStore.findChunk(libraryId, id).ifPresent(candidates::add);
        }

        var vector = embeddingService.embedQuery(query);
        for (SearchHit hit : chunkStore.search(libraryId, vector, 20)) {
            candidates.add(hit.chunk());
        }

        List<Evidence> evidences = new ArrayList<>();
        for (ReadableChunk item : filterReadable(libraryId, candidates)) {
            evidences.add(new Evidence(evidences.size() + 1, item.title(), item.chunk));
        }

        return evidences;
    }

    private record ReadableChunk(StoredChunk chunk, String title) {
    }

    private record PublishedFile(long bookId, String title, Path path, String revision, String hash) {
    }

    public List<ReadableChunk> filterReadable(long libraryId, List<StoredChunk> candidates) {
        var chunks = candidates.stream()
                .filter(c -> c.libraryId() == libraryId && c.locator() != null)
                .filter(c -> c.text() != null && !c.text().isBlank())
                .toList();
        if (chunks.isEmpty()) {
            return List.of();
        }

        var files = Objects.requireNonNull(transactions.execute(
                state -> publishedFiles(libraryId, chunks)
        ));
        Map<Long, Boolean> checked = new HashMap<>();
        Set<UUID> seen = new HashSet<>();
        List<ReadableChunk> result = new ArrayList<>();
        for (StoredChunk chunk : chunks) {
            PublishedFile file = files.get(chunk.bookFileId());
            if (file == null || file.bookId() != chunk.bookId()) continue;
            if (!file.revision().equals(chunk.revision())
                    || !file.hash().equals(chunk.fileHash())) continue;

            if (!checked.computeIfAbsent(chunk.bookFileId(), id -> matchesDisk(file))) continue;
            if (seen.add(chunk.chunkId())) result.add(new ReadableChunk(chunk, file.title()));
            if (result.size() >= MAX_EVIDENCE) break;
        }
        return result;
    }

    private Map<Long, PublishedFile> publishedFiles(long librarayId, List<StoredChunk> chunks) {
        var bookIds = chunks.stream().map(StoredChunk::bookId).collect(Collectors.toSet());
        var fileIds = chunks.stream().map(StoredChunk::bookFileId).collect(Collectors.toSet());
        List<BookEntity> books = bookRepository.findAllWithMetadataByIds(bookIds)
                .stream().filter(b -> b.getLibrary().getId().equals(librarayId))
                .toList();
        var user = authenticationService.getAuthenticatedUser();
        if (!user.getPermissions().isAdmin()) {
            books = restrictionService.applyRestrictions(books, user.getId());
        }

        var states = stateRepository.findByBookFileIdIn(fileIds).stream()
                .filter(s -> s.getLibraryId().equals(librarayId))
                .filter(s -> s.getStatus() == RagIndexStatus.READY)
                .collect(Collectors.toMap(RagIndexStateEntity::getBookFileId, s -> s));

        Map<Long, PublishedFile> result = new HashMap<>();
        for (BookEntity book : books) {
            String title = book.getMetadata() == null ? null : book.getMetadata().getTitle();
            for (var file : book.getBookFiles()) {
                if (!file.isBookFormat() || file.getBookType() != BookFileType.EPUB) continue;
                var state = states.get(file.getId());
                if (state == null || !book.getId().equals(state.getBookId())) continue;
                if (book.getLibraryPath() == null || book.getLibraryPath().getPath() == null) continue;
                result.put(file.getId(), new PublishedFile(
                        book.getId(),
                        (title == null || title.isBlank()) ? file.getFileName() : title,
                        file.getFullFilePath(),
                        state.getActiveRevision(),
                        state.getActiveFileHash()
                ));
            }
        }

        return result;
    }

    private boolean matchesDisk(PublishedFile file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (var in = new DigestInputStream(Files.newInputStream(file.path()), digest)) {
                in.transferTo(OutputStream.nullOutputStream());
            }
            return file.hash().equalsIgnoreCase(HexFormat.of().formatHex(digest.digest()));
        } catch (IOException e) {
            return false;
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    public ChatResponse buildResponse(
            ModelAnswer answer, List<Evidence> evidence, String rewrittenQuery) {

        if (answer.insufficientEvidence()) {
            return new ChatResponse(
                    answer.answer(), true, List.of(), rewrittenQuery
            );
        }

        List<Citation> citations = new ArrayList<>();
        for (Integer sourceId : answer.sourceIds()) {
            Evidence ev = evidence.get(sourceId - 1);
            var chunk = ev.chunk();

            citations.add(new Citation(
                    ev.sourceIndex(),
                    chunk.chunkId(),
                    chunk.bookId(),
                    chunk.bookFileId(),
                    ev.bookTitle(),
                    chunk.locator().chapterTitle(),
                    excerpt(chunk.text(), 400)));
        }


        return new ChatResponse(
                answer.answer(),
                false,
                citations,
                rewrittenQuery
        );
    }

    private String excerpt(String text, int limit) {
        return text.codePointCount(0, text.length()) <= limit
                ? text : text.substring(0, text.offsetByCodePoints(0, limit));
    }


    @CheckLibraryAccess(libraryIdParam = "libraryId")
    public SourceResponse getSource(long libraryId, UUID chunkId) {
        var storedChunk = chunkStore.findChunk(libraryId, chunkId)
                .orElseThrow(() -> new APIException(
                        "Source not found", HttpStatus.NOT_FOUND));

        var readable = filterReadable(libraryId, List.of(storedChunk));

        if (readable.isEmpty()) {
            throw new APIException(
                    "Source not found", HttpStatus.NOT_FOUND);
        }

        var item = readable.getFirst();
        var chunk = item.chunk();
        var locator = chunk.locator();

        return new SourceResponse(
                chunk.bookId(),
                chunk.bookFileId(),
                item.title(),
                locator.chapterTitle(),
                chunk.text(),
                buildSourceLocator(locator)
        );
    }

    private SourceLocator buildSourceLocator(EpubLocator epubLocator) {
        if (epubLocator == null) {
            return null;
        }

        return new SourceLocator(
                epubLocator.spineIndex(),
                epubLocator.sectionHref(),
                epubLocator.paragraphIndex(),
                epubLocator.startOffset(),
                epubLocator.endOffset(),
                epubLocator.anchorText(),
                epubLocator.prefix(),
                epubLocator.suffix()
        );
    }
}