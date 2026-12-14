package org.booklore.service.rag;

public record Evidence(
        int sourceIndex, String bookTitle, StoredChunk chunk
) {
}
