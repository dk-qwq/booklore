package org.booklore.service.rag;

import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import org.booklore.repository.BookFileRepository;
import org.booklore.repository.BookRepository;
import org.booklore.repository.RagIndexStateRepository;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.util.Optional;

@Service
@Lazy
@RequiredArgsConstructor
public class RagIndexService {
    private final BookFileRepository fileRepository;
    private final BookRepository bookRepository;
    private final RagIndexStateRepository stateRepository;
    private final EpubChunkExtractor extractor;
    private final GeminiEmbeddingService embeddingService;
    private final QdrantChunkStore chunkStore;
    private final TransactionTemplate transactions;

    public IndexSource loadSource(long bookFileId) { throw new UnsupportedOperationException(); }
    public String sha256(Path path) { throw new UnsupportedOperationException(); }
    private String computeRevision(long libraryId, long bookId, String title, String fileHash) { throw new UnsupportedOperationException(); }
    public int indexFile(long bookFileId) { throw new UnsupportedOperationException(); }
    private int writeChunks(IndexSource source) { throw new UnsupportedOperationException(); }
    private void beginIndex(IndexSource source) { throw new UnsupportedOperationException(); }
    private void publish(IndexSource source, int chunkCount) { throw new UnsupportedOperationException(); }
    private void markFailed(IndexSource source, String reason) { throw new UnsupportedOperationException(); }
    private void cleanOldVersions(long bookFileId, String activeRevision) { throw new UnsupportedOperationException(); }
    public Optional<String> readyRevision(long bookFileId) { throw new UnsupportedOperationException(); }

    public boolean indexIfChanged(long bookFileId) { throw new UnsupportedOperationException(); }
    public void scheduleBook(long bookId) { throw new UnsupportedOperationException(); }
    public void scheduleRemoval(long bookFileId) { throw new UnsupportedOperationException(); }
    public void syncAll() { throw new UnsupportedOperationException(); }
    public void syncLibrary(long libraryId) { throw new UnsupportedOperationException(); }
    public void removeLibrary(long libraryId) { throw new UnsupportedOperationException(); }

    @PreDestroy
    public void close() { throw new UnsupportedOperationException(); }
}
