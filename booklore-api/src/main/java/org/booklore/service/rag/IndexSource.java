package org.booklore.service.rag;

import java.nio.file.Path;

public record IndexSource(
        long libraryId,
        long bookId,
        long bookFileId,
        String title,
        Path path,
        String fileHash,
        String revision) {
}