package org.booklore.service.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

class SemanticEpubExtractorTest {
    @TempDir Path dir;

    private final TextChunkSplitter single = (text, capacity, overlap) -> {
        assertFalse(text.isBlank());
        assertEquals(768, capacity);
        assertEquals(0, overlap);
        return List.of(new TextSpan(0, text.length()));
    };

    private List<EpubChunk> extract(TextChunkSplitter splitter, String... bodies) throws IOException {
        var p = RagTestProperties.gemini("test");
        return new EpubChunkExtractor(p, splitter).extract(RagEpubFixture.write(dir, bodies));
    }

    @Test
    void keepsShortDialogueAndOriginalIndexes() throws IOException {
        var chunks = extract(single, "<nav>Index</nav><h1>出发</h1><p>走！</p><p>好。</p>");
        assertEquals(1, chunks.size());
        var chunk = chunks.getFirst();
        assertEquals("走！\n\n好。", chunk.text());
        var location = chunk.locator();
        assertEquals("出发", location.chapterTitle());
        assertEquals(1, location.paragraphIndex());
        assertEquals(0, location.startOffset());
        assertEquals(2, location.endOffset());
        assertEquals("走！", location.anchorText());
    }

    @Test
    void breaksAtRemovedContent() throws IOException {
        var chunks = extract(single, """
                <p>甲</p><section epub:type="copyright-page"><p>Copyright information</p></section>
                <p>版权这个词也会出现在小说里。</p>
                """);
        assertEquals(List.of("甲", "版权这个词也会出现在小说里。"), chunks.stream().map(EpubChunk::text).toList());
        assertEquals(2, chunks.getLast().locator().paragraphIndex());
    }

    @Test
    void doesNotJoinAcrossSpines() throws IOException {
        var chunks = extract(single, "<p>甲</p>", "<p>乙</p>");
        assertEquals(List.of("甲", "乙"), chunks.stream().map(EpubChunk::text).toList());
        for (int i = 0; i < 2; i++) {
            var chunk = chunks.get(i);
            assertEquals(i, chunk.chunkIndex());
            assertEquals(i, chunk.locator().spineIndex());
            assertEquals(0, chunk.locator().paragraphIndex());
            assertTrue(chunk.locator().sectionHref().endsWith("ch" + i + ".xhtml"));
        }
    }

    @Test
    void keepsNestedTextInReadingOrder() throws IOException {
        var chunks = extract(single, """
                <div>Before <i>the</i> chapter<div>Nested</div>
                <p>One&#160;two<br/>The Rabbit <em>took a watch</em>.</p>After</div>
                <div>𠀀</div><script>skip me</script>
                """);
        assertEquals(List.of("Before the chapter\n\nNested\n\nOne two The Rabbit took a watch.\n\nAfter\n\n𠀀"),
                chunks.stream().map(EpubChunk::text).toList());
    }

    @Test
    void keepsFullTextWithFirstParagraphLocator() throws IOException {
        var chunks = extract((text, size, overlap) -> {
            assertEquals("甲😀乙\n\n尾段\n\n再见", text);
            return List.of(new TextSpan(0, 3), new TextSpan(3, 8), new TextSpan(10, 12));
        }, "<p>甲😀乙</p><p>尾段</p><p>再见</p>");
        assertEquals(List.of("甲😀", "乙\n\n尾段", "再见"), chunks.stream().map(EpubChunk::text).toList());
        assertEquals(List.of(0, 1, 2), chunks.stream().map(EpubChunk::chunkIndex).toList());
        var first = chunks.get(1).locator();
        assertEquals(0, first.paragraphIndex());
        assertEquals(3, first.startOffset());
        assertEquals(4, first.endOffset());
        assertEquals("乙", first.anchorText());
        assertEquals(2, chunks.getLast().locator().paragraphIndex());
        assertEquals(0, chunks.getLast().locator().startOffset());
    }

    @Test
    void convertsBothOffsetsInsideALaterParagraph() throws IOException {
        var chunks = extract((text, size, overlap) -> {
            assertEquals("开头\n\n甲😀乙丙", text);
            return List.of(new TextSpan(0, 2), new TextSpan(4, 7), new TextSpan(7, 9));
        }, "<p>开头</p><p>甲😀乙丙</p>");

        var last = chunks.get(2);
        assertEquals("乙丙", last.text());
        assertEquals(1, last.locator().paragraphIndex());
        assertEquals(3, last.locator().startOffset());
        assertEquals(5, last.locator().endOffset());
    }

    @Test
    void clipsCrossParagraphLocatorWhenFirstParagraphStartsAfterZero() throws IOException {
        var chunks = extract((text, size, overlap) -> {
            assertEquals("开头\n\n甲😀乙\n\n尾段", text);
            return List.of(new TextSpan(0, 2), new TextSpan(4, 7), new TextSpan(7, 12));
        }, "<p>开头</p><p>甲😀乙</p><p>尾段</p>");

        // The second paragraph occupies [4, 8). Only [7, 8) belongs to it.
        var last = chunks.get(2);
        assertEquals("乙\n\n尾段", last.text());
        assertEquals(1, last.locator().paragraphIndex());
        assertEquals(3, last.locator().startOffset());
        assertEquals(4, last.locator().endOffset());
        assertEquals("乙", last.locator().anchorText());
    }

    private void reject(String name, String body, int... coordinates) {
        var called = new AtomicBoolean();
        assertThrows(RuntimeException.class, () -> extract((text, size, overlap) -> {
            called.set(true);
            var spans = new java.util.ArrayList<TextSpan>();
            for (int i = 0; i < coordinates.length; i += 2) {
                spans.add(new TextSpan(coordinates[i], coordinates[i + 1]));
            }
            return spans;
        }, body), name);
        assertTrue(called.get(), name);
    }

    @Test
    void rejectsPartialOrInvalidSpans() {
        String body = "<p>甲😀乙</p><p>尾段</p>";
        reject("empty", body);
        reject("negative", body, -1, 8);
        reject("past end", body, 0, 9);
        reject("empty span", body, 0, 0, 0, 8);
        reject("surrogate pair", body, 0, 2, 2, 8);
        reject("gap", body, 0, 1, 3, 8);
        reject("missing prefix", body, 1, 8);
        reject("missing suffix", body, 0, 7);
        reject("overlap", body, 0, 4, 3, 8);
        reject("unordered", body, 6, 8, 0, 4);
        reject("separator start", body, 0, 4, 5, 8);
        reject("separator end", body, 0, 5, 6, 8);
        reject("over capacity", "<p>" + "甲".repeat(769) + "</p>", 0, 769);
    }

    @Test
    void capacityIsInCodePoints() throws IOException {
        var text = "甲" + "😀".repeat(767);
        assertEquals(text, extract(single, "<p>" + text + "</p>").getFirst().text());
    }
}
