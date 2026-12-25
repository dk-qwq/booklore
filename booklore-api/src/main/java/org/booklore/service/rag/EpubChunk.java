package org.booklore.service.rag;

public record EpubChunk(int chunkIndex, String text, EpubLocator locator, int level) {
    public EpubChunk(int chunkIndex, String text, EpubLocator locator) {
        this(chunkIndex, text, locator, 0);
    }
}
