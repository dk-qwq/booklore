package org.booklore.service.rag;

import java.util.UUID;

public record StoredChunk(
        UUID chunkId,
        int chunkIndex,
        String text,
        EpubLocator locator,
        long libraryId,
        long bookId,
        long bookFileId,
        String fileHash,
        String revision,
        int level) {

}
