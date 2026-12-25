package org.booklore.service.rag;

import io.documentnode.epub4j.domain.Book;
import io.documentnode.epub4j.domain.Resource;
import io.documentnode.epub4j.epub.EpubWriter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EpubChunkExtractorTest {
    @TempDir
    Path tempDir;

    @Test
    void mergesDialogueAndPreservesSpineOrder() throws IOException {
        var path = RagEpubFixture.write(tempDir, "<p>白兔掏出了什么？</p><p>一块怀表。</p>",
                "<p>他们接着去了哪里？</p><p>兔子洞。</p>");
        var chunks = new EpubChunkExtractor(RagTestProperties.gemini("test"), single).extract(path);
        assertEquals(List.of("白兔掏出了什么？\n\n一块怀表。", "他们接着去了哪里？\n\n兔子洞。"),
                chunks.stream().map(EpubChunk::text).toList());
        assertEquals(List.of(0, 1), chunks.stream().map(c -> c.locator().spineIndex()).toList());
        assertTrue(chunks.getLast().locator().sectionHref().endsWith("ch1.xhtml"));
    }

    @Test
    void adjacentChunksKeepUnicodeBoundariesAndLocatorOffsets() throws IOException {
        String text = "甲".repeat(448) + "📖".repeat(64) + "乙".repeat(448) + "丙".repeat(140);
        var chunks = extract("<p>" + text + "</p>", cutAt(text.offsetByCodePoints(0, 768)));
        assertEquals(2, chunks.size());
        int[] starts = {0, 768};
        int[] ends = {768, 1100};
        for (int i = 0; i < chunks.size(); i++) {
            var chunk = chunks.get(i);
            var locator = chunk.locator();
            assertEquals(text.offsetByCodePoints(0, starts[i]), locator.startOffset());
            assertEquals(text.offsetByCodePoints(0, ends[i]), locator.endOffset());
            assertEquals(text.substring(locator.startOffset(), locator.endOffset()), chunk.text());
            assertTrue(chunk.text().contains(locator.anchorText()));
        }
    }

    @Test
    void eachPieceUsesItsOwnAnchorAndTheCorrectOccurrenceInTheParagraph() throws IOException {
        String repeated = "重复".repeat(40);
        String first = repeated + "甲".repeat(680) + "。";
        String second = repeated + "乙".repeat(100);
        String paragraph = first + second;
        List<EpubChunk> chunks = extract("<p>" + paragraph + "</p>", cutAt(first.length()));

        assertEquals(2, chunks.size());
        assertEquals(first, chunks.getFirst().text());
        assertEquals(second, chunks.getLast().text());
        EpubLocator locator = chunks.getLast().locator();
        assertEquals(0, locator.paragraphIndex());
        assertEquals(first.length(), locator.startOffset());
        assertEquals(paragraph.length(), locator.endOffset());
        assertTrue(locator.prefix().endsWith("甲。"));
        assertEquals(repeated, locator.anchorText());
        assertEquals("乙".repeat(40), locator.suffix());
        assertNotEquals(chunks.getFirst().locator(), locator);
    }

    @Test
    void hardCutsAndAnchorContextRespectUnicodeCodePoints() throws IOException {
        String first = "甲".repeat(79) + "😀" + "乙".repeat(39) + "🌱" + "丙".repeat(647) + "📖";
        String second = "丁".repeat(110);
        String paragraph = first + second;
        List<EpubChunk> chunks = extract("<p>" + paragraph + "</p>", cutAt(first.length()));

        assertEquals(List.of(first, second), chunks.stream().map(EpubChunk::text).toList());
        assertTrue(chunks.getFirst().locator().anchorText().endsWith("😀"));
        assertTrue(chunks.getFirst().locator().suffix().endsWith("🌱"));
        assertTrue(chunks.getLast().locator().prefix().endsWith("📖"));
        for (EpubChunk chunk : chunks) {
            EpubLocator locator = chunk.locator();
            assertEquals(chunk.text(), paragraph.substring(locator.startOffset(), locator.endOffset()));
            assertFalse(locator.anchorText().isBlank());
            assertTrue(chunk.text().contains(locator.anchorText()));
            for (String value : List.of(chunk.text(), locator.anchorText(), locator.prefix(), locator.suffix())) {
                assertFalse(value.codePoints().anyMatch(cp -> cp >= 0xD800 && cp <= 0xDFFF));
            }
        }
    }

    @Test
    void mixedContainersPreserveReadingOrderAndSearchableText() throws IOException {
        String line = "The Rabbit took a watch out of its pocket.";
        List<EpubChunk> chunks = extract("""
                <nav>Contents</nav>
                <div>Before <i>the</i> chapter<div>Nested</div>
                <p>One&#160;two<br/>The Rabbit <em>took a watch</em> out of its pocket.</p>After</div>
                <div>𠀀</div><script>skip me</script>
                """, (text, capacity, overlap) -> List.of(
                        new TextSpan(0, text.indexOf("Nested") + "Nested".length()),
                        new TextSpan(text.indexOf("One two"), text.length())));
        assertEquals(List.of("Before the chapter\n\nNested", "One two " + line + "\n\nAfter\n\n𠀀"),
                chunks.stream().map(EpubChunk::text).toList());
        assertEquals(line, chunks.getLast().locator().anchorText());
        assertEquals("One two", chunks.getLast().locator().prefix());
        assertEquals(1, chunks.getLast().chunkIndex());
        assertEquals(2, chunks.getLast().locator().paragraphIndex());
    }

    private final TextChunkSplitter single = (text, capacity, overlap) -> List.of(new TextSpan(0, text.length()));

    private TextChunkSplitter cutAt(int offset) {
        return (text, capacity, overlap) -> List.of(new TextSpan(0, offset), new TextSpan(offset, text.length()));
    }

    private List<EpubChunk> extract(String body, TextChunkSplitter splitter) throws IOException {
        var extractor = new EpubChunkExtractor(RagTestProperties.gemini("test"), splitter);
        Book book = new Book();
        book.getMetadata().addTitle("Locator test");
        String xhtml = """
                <html xmlns="http://www.w3.org/1999/xhtml">
                <head><title>Chapter one</title></head>
                <body>%s</body></html>
                """.formatted(body);
        book.addSection("Chapter one", new Resource(xhtml.getBytes(StandardCharsets.UTF_8), "one.xhtml"));
        Path epub = tempDir.resolve("sample.epub");
        try (var output = Files.newOutputStream(epub)) {
            new EpubWriter().write(book, output);
        }
        return extractor.extract(epub);
    }
}
