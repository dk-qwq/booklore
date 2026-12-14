package org.booklore.service.rag;

/** Offsets are UTF-16 indices in the normalized paragraph, with an exclusive end. */
public record EpubLocator(
        int spineIndex,
        String sectionHref,
        String chapterTitle,
        int paragraphIndex,
        int startOffset,
        int endOffset,
        String anchorText,
        String prefix,
        String suffix) {
}
