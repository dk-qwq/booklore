package org.booklore.service.rag;

public record EpubChunk(int chunkIndex, String text, EpubLocator locator) {
}
