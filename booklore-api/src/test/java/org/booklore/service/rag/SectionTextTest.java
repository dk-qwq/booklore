package org.booklore.service.rag;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SectionTextTest {
    @Test
    void joinsParagraphsKeepingOriginalIndexesAndUtf16Offsets() {
        var section = SectionText.join(List.of(
                new BodyParagraph(7, "甲😀乙"),
                new BodyParagraph(8, "尾段"),
                new BodyParagraph(9, "再见")));
        assertEquals("甲😀乙\n\n尾段\n\n再见", section.text());
        var expected = List.of(new ParagraphSpan(7, 0, 4),
                new ParagraphSpan(8, 6, 8), new ParagraphSpan(9, 10, 12));
        assertEquals(new SectionText(section.text(), expected), section);
        for (var span : expected) {
            assertEquals(span, section.paragraphAt(span.start()));
            assertEquals(span, section.paragraphAt(span.end() - 1));
        }
        for (int gap : new int[]{-1, 4, 5, 8, 9, 12}) {
            assertThrows(IllegalArgumentException.class, () -> section.paragraphAt(gap), "offset " + gap);
        }
    }

    @Test
    void repeatedTextDoesNotReuseFirstOccurrence() {
        var section = SectionText.join(List.of(new BodyParagraph(3, "好。"), new BodyParagraph(4, "好。")));
        assertEquals(new ParagraphSpan(4, 4, 6), section.paragraphAt(4));
    }

    @Test
    void singleParagraphHasNoExtraSeparators() {
        var section = SectionText.join(List.of(new BodyParagraph(42, "𠀀")));
        assertEquals("𠀀", section.text());
        assertEquals(new SectionText("𠀀", List.of(new ParagraphSpan(42, 0, 2))), section);
    }
}
