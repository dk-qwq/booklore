package org.booklore.service.rag;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.booklore.config.RagProperties;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.RagIndexStateEntity;
import org.booklore.model.enums.BookFileType;
import org.booklore.model.enums.RagIndexStatus;
import org.booklore.repository.BookFileRepository;
import org.booklore.repository.BookRepository;
import org.booklore.repository.RagIndexStateRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

@Slf4j
@Service
@Lazy
@RequiredArgsConstructor
public class RagIndexService {
    private static final String CHUNK_VERSION = "epub-v5";

    private final BookFileRepository fileRepository;
    private final BookRepository bookRepository;
    private final RagIndexStateRepository stateRepository;
    private final EpubChunkExtractor extractor;
    private final EmbeddingService embeddingService;
    private final QdrantChunkStore chunkStore;
    private final TransactionTemplate transactions;
    private final ObjectMapper objectMapper;
    private final RagProperties ragProperties;
    private final BookSummaryService summaryService;

    @Value("${RAG_ONLY_BOOK_FILE_ID:#{null}}")
    private Long onlyBookFileId;

    @Value("${RAG_PROGRESS_FILE:}")
    private String progressFile;

    private boolean inScope(long bookFileId) {
        return onlyBookFileId == null || onlyBookFileId == bookFileId;
    }

    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    // Cache successes only. After a restart, each file gets one reconciliation pass.
    private final Map<Long, String> cleanedRevisions = new ConcurrentHashMap<>();

    private record SourceSnapshot(long libraryId, long bookId, String title, Path path) {
    }

    private static class SourceUnavailableException extends IllegalStateException {
        SourceUnavailableException(String message) {
            super(message);
        }
    }

    public IndexSource loadSource(long bookFileId) {
        var snapshot = Objects.requireNonNull(transactions.execute(status -> readSnapshot(bookFileId)));
        Path path = snapshot.path();
        if (!Files.isRegularFile(path) || !Files.isReadable(path)) {
            throw new SourceUnavailableException("EPUB file is not readable");
        }

        String fileHash = sha256(path);
        String revision = computeRevision(snapshot.libraryId(), snapshot.bookId(), snapshot.title(), fileHash);
        return new IndexSource(snapshot.libraryId(), snapshot.bookId(), bookFileId,
                snapshot.title(), path, fileHash, revision);
    }

    // Read entity fields inside the caller's transaction. File hashing stays outside.
    private SourceSnapshot readSnapshot(long bookFileId) {
        var file = fileRepository.findById(bookFileId)
                .orElseThrow(() -> new SourceUnavailableException("Missing book file " + bookFileId));
        var book = file.getBook();
        if (book == null || Boolean.TRUE.equals(book.getDeleted())) {
            throw new SourceUnavailableException("Book is missing or deleted");
        }
        if (!file.isBookFormat() || file.getBookType() != BookFileType.EPUB) {
            throw new SourceUnavailableException("Not an EPUB file");
        }
        if (book.getLibrary() == null || book.getLibraryPath() == null
                || book.getLibraryPath().getPath() == null || file.getFileSubPath() == null
                || file.getFileName() == null) {
            throw new SourceUnavailableException("Missing library or path");
        }

        var metadata = book.getMetadata();
        String title = metadata == null ? null : metadata.getTitle();
        if (title == null || title.isBlank()) {
            title = file.getFileName();
        }
        return new SourceSnapshot(book.getLibrary().getId(), book.getId(), title, file.getFullFilePath());
    }

    public String sha256(Path path) {
        MessageDigest digest = sha256Digest();
        try (var in = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int len;
            while ((len = in.read(buffer)) != -1) {
                digest.update(buffer, 0, len);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read file: " + path, e);
        }
        return HexFormat.of().formatHex(digest.digest());
    }

    private static MessageDigest sha256Digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private String computeRevision(long libraryId, long bookId, String title, String fileHash) {
        var e = ragProperties.embedding();
        var c = ragProperties.chunking();
        var inputs = List.of(
                fileHash,
                bookId,
                libraryId,
                title,
                e.provider(), e.model(), e.dimensions(),
                c.chunkSize(), c.overlap(),
                CHUNK_VERSION, String.valueOf(summaryService.recipe())
        );

        byte[] bytes = objectMapper.writeValueAsBytes(inputs);

        return HexFormat.of().formatHex(sha256Digest().digest(bytes));
    }

    private record IndexResult(
            int chunkCount,
            boolean changed
    ) {
    }

    private boolean isIndexComplete(RagIndexStateEntity state, IndexSource source) {
        // Chat only accepts published rows. A matching retained revision may be
        // left behind by a failed or interrupted rebuild of a different edition.
        return state != null
                && state.getStatus() == RagIndexStatus.READY
                && state.getPendingRevision() == null
                && sameOwner(state, source)
                && Objects.equals(state.getActiveFileHash(), source.fileHash())
                && Objects.equals(state.getActiveRevision(), source.revision())
                && state.getChunkCount() > 0
                && chunkStore.countChunks(source.bookFileId(), source.revision())
                == state.getChunkCount();
    }

    private IndexResult doIndex(long bookFileId) {
        return doIndex(bookFileId, null);
    }

    // Bounded locks also cover direct indexFile calls outside the single-thread executor.
    // Single bean/process only. The removal path may re-enter doIndex on restoration.
    private final Object[] writers = java.util.stream.IntStream.range(0, 32)
            .mapToObj(i -> new Object()).toArray();

    private Object writer(long id) { return writers[Math.floorMod(id, writers.length)]; }

    private IndexResult doIndex(long bookFileId, RagSyncProgress progress) {
        synchronized (writer(bookFileId)) {
            return indexLocked(bookFileId, progress);
        }
    }

    private IndexResult indexLocked(long bookFileId, RagSyncProgress progress) {
        if (!inScope(bookFileId)) {
            throw new IllegalArgumentException("File outside configured RAG indexing scope");
        }
        chunkStore.ensureCollection();

        IndexSource source = loadSource(bookFileId);

        RagIndexStateEntity state = stateRepository.findByBookFileId(bookFileId)
                .orElse(null);

        if (isIndexComplete(state, source)) {
            if (!source.revision().equals(cleanedRevisions.get(bookFileId))) {
                tryCleanOldVersions(bookFileId, source.revision());
            }
            return new IndexResult(state.getChunkCount(), false);
        }

        cleanedRevisions.remove(bookFileId);
        beginIndex(source);

        int count;

        try {
            count = writeChunks(source, progress);
            publish(source, count);
        } catch (RuntimeException e) {
            try {
                markFailed(source, e.getMessage());
            } catch (RuntimeException e2) {
                e.addSuppressed(e2);
            }
            throw e;
        }

        tryCleanOldVersions(bookFileId, source.revision());
        return new IndexResult(count, true);
    }

    public int indexFile(long bookFileId) {
        return doIndex(bookFileId).chunkCount();
    }

    private int writeChunks(IndexSource source, RagSyncProgress progress) {
        List<EpubChunk> chunks = extractor.extract(source.path());

        if (chunks.isEmpty()) {
            throw new IllegalStateException("No chunks extracted");
        }
        var expanded = summaryService.expandWithSummaries(source.bookFileId(), chunks,
                (level, done, total, active) -> {
                    if (progress != null && progress.enabled()) {
                        progress.summary(source.path(), level, done, total, active);
                    }
                });
        var reused = chunkStore.reusableChunks(source, expanded);
        chunks = expanded.stream().filter(chunk -> !reused.contains(chunk.chunkIndex())).toList();
        log.info("RAG file {}: reusing {} of {} chunks", source.bookFileId(), reused.size(), expanded.size());
        if (progress != null) progress.extracted(source.path(), expanded.size(), reused.size());
        var config = ragProperties.embedding();
        record Batch(List<EpubChunk> chunks, Future<List<List<Float>>> vectors) {
        }
        var pending = new ArrayDeque<Batch>();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            int next = 0;
            int written = 0;
            try {
                while (written < chunks.size()) {
                    // Limit outstanding batches and commit in source order.
                    while (next < chunks.size() && pending.size() < config.concurrency()) {
                        int end = Math.min(next + config.batchSize(), chunks.size());
                        var batch = chunks.subList(next, end);
                        var texts = batch.stream().map(EpubChunk::text).toList();
                        pending.addLast(new Batch(batch, workers.submit(() -> {
                            if (progress == null) return embeddingService.embedDocuments(source.title(), texts);
                            // Executor tasks do not inherit the sync thread's scoped values.
                            return ScopedValue.where(RagHttpRetry.ON_RETRY, progress::retry)
                                    .call(() -> embeddingService.embedDocuments(source.title(), texts));
                        })));
                        next = end;
                    }
                    var batch = pending.removeFirst();
                    chunkStore.upsertChunks(source, batch.chunks(), batch.vectors().get());
                    written += batch.chunks().size();
                    if (progress != null) progress.written(reused.size() + written);
                }
            } finally {
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Indexing interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException cause) throw cause;
            throw new IllegalStateException("Embedding failed", e.getCause());
        }

        long count = chunkStore.countChunks(source.bookFileId(), source.revision());

        if (count != expanded.size()) {
            throw new IllegalStateException("Chunks count mismatch");
        }

        return expanded.size();
    }

    private void beginIndex(IndexSource source) {
        transactions.executeWithoutResult(status -> {
            RagIndexStateEntity state = stateRepository.findByBookFileId(source.bookFileId())
                    .orElseGet(RagIndexStateEntity::new);

            if (state.getId() != null && !sameOwner(state, source)) {
                state.setActiveFileHash(null);
                state.setActiveRevision(null);
                state.setChunkCount(0);
                state.setIndexedAt(null);
            }

            state.setBookFileId(source.bookFileId());
            state.setBookId(source.bookId());
            state.setLibraryId(source.libraryId());

            state.setPendingRevision(source.revision());
            state.setStatus(RagIndexStatus.INDEXING);
            state.setFailureReason(null);
            state.setUpdatedAt(Instant.now());

            stateRepository.save(state);
        });
    }

    private void publish(IndexSource source, int chunkCount) {
        IndexSource current = loadSource(source.bookFileId());
        if (!current.revision().equals(source.revision())) {
            throw new IllegalStateException("Source changed during indexing");
        }

        transactions.executeWithoutResult(status -> {
            var state = stateRepository.findByBookFileId(source.bookFileId())
                    .orElseThrow(() -> new IllegalStateException("Index state not found"));

            if (!Objects.equals(state.getPendingRevision(), source.revision())) {
                throw new IllegalStateException("Pending revision mismatch");
            }
            if (state.getStatus() != RagIndexStatus.INDEXING) {
                throw new IllegalStateException("Index is not being built");
            }
            var latest = readSnapshot(source.bookFileId());
            if (!sameOwner(state, source) || latest.bookId() != current.bookId()
                    || latest.libraryId() != current.libraryId() || !latest.title().equals(current.title())
                    || !latest.path().equals(current.path())) {
                throw new IllegalStateException("Source changed before publication");
            }

            state.setActiveRevision(source.revision());
            state.setActiveFileHash(source.fileHash());
            state.setChunkCount(chunkCount);
            state.setStatus(RagIndexStatus.READY);

            Instant now = Instant.now();
            state.setIndexedAt(now);
            state.setUpdatedAt(now);

            state.setPendingRevision(null);
            state.setFailureReason(null);

            stateRepository.save(state);
        });
    }

    private void markFailed(IndexSource source, String reason) {
        transactions.executeWithoutResult(status -> {
            var state = stateRepository.findByBookFileId(source.bookFileId())
                    .orElse(null);

            if (state == null || !Objects.equals(state.getPendingRevision(), source.revision())) {
                return;
            }

            String message = reason == null ? "Unknown error" : reason;
            if (message.length() > 500) {
                message = message.substring(0, 500);
            }

            state.setPendingRevision(null);
            state.setStatus(RagIndexStatus.FAILED);
            state.setFailureReason(message);
            state.setUpdatedAt(Instant.now());

            stateRepository.save(state);
        });
    }

    private void tryCleanOldVersions(long bookFileId, String activeRevision) {
        try {
            cleanOldVersions(bookFileId, activeRevision);
        } catch (RuntimeException e) {
            log.warn("Old revision cleanup failed for file {}, will retry on next sync", bookFileId, e);
        }
    }

    private void cleanOldVersions(long bookFileId, String activeRevision) {
        var state = stateRepository.findByBookFileId(bookFileId)
                .orElse(null);

        if (state == null || activeRevision == null || !activeRevision.equals(state.getActiveRevision())) {
            return;
        }

        for (String revision : chunkStore.listRevisions(bookFileId)) {
            if (activeRevision.equals(revision) || Objects.equals(state.getPendingRevision(), revision)) {
                continue;
            }
            chunkStore.deleteRevision(bookFileId, revision);
        }
        if (state.getPendingRevision() == null) {
            cleanedRevisions.put(bookFileId, activeRevision);
        }
    }

    public Optional<String> readyRevision(long bookFileId) {
        var state = stateRepository.findByBookFileId(bookFileId).orElse(null);
        if (state == null || state.getActiveRevision() == null || state.getActiveFileHash() == null) {
            return Optional.empty();
        }

        IndexSource current;
        try {
            current = loadSource(bookFileId);
        } catch (SourceUnavailableException | UncheckedIOException e) {
            // The file may disappear even after the readability check.
            return Optional.empty();
        }

        if (!sameOwner(state, current) || !state.getActiveFileHash().equals(current.fileHash())) {
            return Optional.empty();
        }
        return Optional.of(state.getActiveRevision());
    }

    private static boolean sameOwner(RagIndexStateEntity state, IndexSource source) {
        return Objects.equals(state.getBookId(), source.bookId())
                && Objects.equals(state.getLibraryId(), source.libraryId());
    }

    public boolean indexIfChanged(long bookFileId) {
        return doIndex(bookFileId).changed();
    }

    private void indexBook(Long bookId) {
        BookEntity book = bookRepository.findByIdWithBookFiles(bookId)
                .orElse(null);
        if (book == null) {
            return;
        }

        for (BookFileEntity file : book.getBookFiles()) {
            if (!file.isBookFormat()) continue;
            if (file.getBookType() != BookFileType.EPUB) continue;

            try {
                if (inScope(file.getId())) indexIfChanged(file.getId());
            } catch (RuntimeException e) {
                log.error("Failed to index file {}", file.getId(), e);
            }
        }
    }

    private void indexBookSafely(Long bookId) {
        try {
            indexBook(bookId);
        } catch (RuntimeException e) {
            log.error("Failed to index file {}", bookId, e);
        }
    }

    public void scheduleBook(long bookId) {
        executor.execute(() -> indexBookSafely(bookId));
    }

    public void syncLibrary(long libraryId) {
        executor.execute(() -> {
            try {
                Set<Long> bookIds = bookRepository.findBookIdsByLibraryId(libraryId);
                for (Long bookId : bookIds) {
                    indexBookSafely(bookId);
                }
            } catch (RuntimeException e) {
                log.error("Failed to sync library {}", libraryId, e);
            }
        });
    }

    public void scheduleBookAfterCommit(long bookId) {
        afterCommit(() -> scheduleBook(bookId));
    }

    public void scheduleRemovalAfterCommit(long bookFileId) {
        afterCommit(() -> scheduleRemoval(bookFileId));
    }

    private enum RemovalAction {
        REMOVE,
        REINDEX,
        SKIP
    }

    private void removeFileIndex(long bookFileId) {
        synchronized (writer(bookFileId)) {
            removeLocked(bookFileId);
        }
    }

    private void removeLocked(long bookFileId) {
        if (!inScope(bookFileId)) return;
        RemovalAction action = checkRemoval(bookFileId);

        if (action == RemovalAction.REINDEX) {
            doIndex(bookFileId);
            return;
        }
        if (action == RemovalAction.SKIP) {
            return;
        }

        Boolean shouldDelete = transactions.execute(status -> {
            var state = stateRepository.findByBookFileId(bookFileId)
                    .orElse(null);
            if (state == null) {
                return false;
            }

            state.setActiveRevision(null);
            state.setActiveFileHash(null);
            state.setPendingRevision(null);
            state.setChunkCount(0);
            state.setIndexedAt(null);

            state.setFailureReason(null);
            state.setStatus(RagIndexStatus.DELETING);
            state.setUpdatedAt(Instant.now());

            stateRepository.save(state);
            return true;
        });
        if (!Boolean.TRUE.equals(shouldDelete)) {
            return;
        }

        cleanedRevisions.remove(bookFileId);
        chunkStore.deleteBookFile(bookFileId);

        transactions.executeWithoutResult(status -> {
            var state = stateRepository.findByBookFileId(bookFileId)
                    .orElse(null);

            if (state == null) return;

            if (state.getStatus() != RagIndexStatus.DELETING) {
                return;
            }

            stateRepository.deleteByBookFileId(bookFileId);
        });
    }

    private RemovalAction checkRemoval(long bookFileId) {
        return Objects.requireNonNull(transactions.execute(status -> {
            var file = fileRepository.findById(bookFileId)
                    .orElse(null);
            if (file == null) {
                return RemovalAction.REMOVE;
            }

            var book = file.getBook();
            if (book == null || book.getLibrary() == null) {
                return RemovalAction.SKIP;
            }
            if (Boolean.TRUE.equals(book.getDeleted())) {
                return RemovalAction.SKIP;
            }

            if (!file.isBookFormat() || file.getBookType() != BookFileType.EPUB) {
                return RemovalAction.REMOVE;
            }

            return RemovalAction.REINDEX;
        }));
    }

    public void scheduleRemoval(long bookFileId) {
        executor.execute(() -> {
            try {
                removeFileIndex(bookFileId);
            } catch (RuntimeException e) {
                log.error("Failed to remove file {}", bookFileId, e);
            }
        });
    }

    public void removeLibrary(long libraryId) {
        executor.execute(() -> {
            var states = stateRepository.findByLibraryId(libraryId);

            for (var state : states) {
                long bookFileId = state.getBookFileId();
                try {
                    removeFileIndex(bookFileId);
                } catch (RuntimeException e) {
                    log.error("Failed to remove file {}", bookFileId, e);
                }
            }
        });
    }

    public void removeLibraryAfterCommit(long libraryId) {
        afterCommit(() -> removeLibrary(libraryId));
    }

    public void syncLibraryAfterCommit(long libraryId) {
        afterCommit(() -> syncLibrary(libraryId));
    }

    private void doSyncAll(RagSyncProgress progress) {
        int changed = 0;
        int skipped = 0;
        int failed = 0;

        var fileIds = fileRepository.findAllBookFileIdsByType(BookFileType.EPUB);
        if (progress.enabled()) {
            var scopedIds = new HashSet<>(fileIds);
            scopedIds.removeIf(id -> !inScope(id));
            try {
                progress.start(scopedIds, stateRepository.findAll());
            } catch (RuntimeException ex) {
                log.warn("Cannot load previous RAG progress. Continuing without history", ex);
                progress.start(scopedIds, List.of());
            }
        }

        for (Long fileId : fileIds) {
            if (!inScope(fileId)) continue;
            progress.beginFile(fileId);
            try {
                var result = doIndex(fileId, progress);
                if (result.changed()) {
                    changed++;
                } else {
                    skipped++;
                }
            } catch (RuntimeException e) {
                log.error("Failed to index file {}", fileId, e);
                failed++;
            }
            progress.endFile(changed, skipped, failed, fileId);
            if (Thread.currentThread().isInterrupted()) {
                progress.abort();
                return;
            }
        }

        int cleanupFailed = 0;
        Set<Long> currentIds = new HashSet<>(fileIds);

        var states = stateRepository.findAll();
        for (var state : states) {
            long fileId = state.getBookFileId();
            if (inScope(fileId) && !currentIds.contains(fileId)) {
                try {
                    removeFileIndex(fileId);
                } catch (RuntimeException e) {
                    log.error("Failed to remove file {}", fileId, e);
                    cleanupFailed++;
                }
            }
        }

        progress.complete(cleanupFailed);
        log.info("RAG sync completed: changed={}, skipped={}, failed={}, cleanupFailed={}",
                changed, skipped, failed, cleanupFailed);
    }

    private final AtomicBoolean syncScheduled = new AtomicBoolean(false);

    public void syncAll() {
        if (!syncScheduled.compareAndSet(false, true)) {
            return;
        }

        try {
            executor.execute(() -> {
                try {
                    var progress = new RagSyncProgress(progressFile, objectMapper, ragProperties.qdrant().collection());
                    try {
                        ScopedValue.where(RagHttpRetry.ON_RETRY, progress::retry).run(() -> doSyncAll(progress));
                    } catch (RuntimeException e) {
                        progress.abort();
                        throw e;
                    }
                } catch (RuntimeException e) {
                    log.error("Failed to sync all", e);
                } finally {
                    syncScheduled.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            syncScheduled.set(false);
            throw e;
        }
    }

    @PreDestroy
    public void close() {
        executor.shutdown();

        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                executor.shutdownNow();
            }
        } catch (InterruptedException e) {
            executor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    private void afterCommit(Runnable task) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            task.run();
            return;
        }

        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        task.run();
                    }
                }
        );
    }
}
