package org.booklore.model.dto;



public record SourceResponse(
        long bookId,
        long bookFileId,
        String bookTitle,
        String chapterTitle,
        String excerpt,
        SourceLocator locator) {
}