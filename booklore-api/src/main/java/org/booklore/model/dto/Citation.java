package org.booklore.model.dto;

import java.util.UUID;

public record Citation(
        int sourceIndex,      // 本轮证据编号，从 1 开始
        UUID chunkId,
        long bookId,
        long bookFileId,
        String bookTitle,
        String chapterTitle,
        String excerpt) {
}
