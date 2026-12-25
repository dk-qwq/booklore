package org.booklore.service.rag;

import java.util.ArrayList;
import java.util.List;

record BodyParagraph(int paragraphIndex, String text) {
}

record ParagraphSpan(int paragraphIndex, int start, int end) {

}

public record SectionText(String text, List<ParagraphSpan> paragraphs) {

    static SectionText join(List<BodyParagraph> paragraphs) {
        StringBuilder text = new StringBuilder();
        List<ParagraphSpan> spanList = new ArrayList<>();
        for (BodyParagraph bodyParagraph : paragraphs) {
            if (!spanList.isEmpty()) {
                text.append("\n\n");
            }
            int start = text.length();
            text.append(bodyParagraph.text());
            int end = text.length();

            spanList.add(new ParagraphSpan(bodyParagraph.paragraphIndex(), start, end));
        }

        return new SectionText(text.toString(), List.copyOf(spanList));
    }

    ParagraphSpan paragraphAt(int offset) {
        for (ParagraphSpan span : paragraphs) {
            if (offset >= span.start() && offset < span.end()) {
                return span;
            }
        }
        throw new IllegalArgumentException("No such paragraph at index " + offset);
    }

}
