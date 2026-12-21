package org.booklore.model.dto;

public record SourceLocator(
        int spineIndex,
        String sectionHref,
        int paragraphIndex,
        int startOffset,
        int endOffset,
        String anchorText,
        String prefix,
        String suffix) {
}