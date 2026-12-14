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

    private final EpubChunkExtractor extractor = new EpubChunkExtractor();

    @Test
    void eachPieceUsesItsOwnAnchorAndTheCorrectOccurrenceInTheParagraph() throws IOException {
        String repeated = "重复".repeat(40);
        String first = repeated + "甲".repeat(680) + "。";
        String second = repeated + "乙".repeat(100);
        String paragraph = first + second;
        List<EpubChunk> chunks = extract("<p>" + paragraph + "</p>");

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
        String first = "甲".repeat(79) + "😀" + "乙".repeat(39) + "🌱" + "丙".repeat(679) + "📖";
        String second = "丁".repeat(110);
        String paragraph = first + second;
        List<EpubChunk> chunks = extract("<p>" + paragraph + "</p>");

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
                """);
        assertEquals(List.of("Before the chapter", "Nested", "One two " + line, "After", "𠀀"),
                chunks.stream().map(EpubChunk::text).toList());
        assertEquals(line, chunks.get(2).locator().anchorText());
        assertEquals("One two", chunks.get(2).locator().prefix());
        for (int i = 0; i < chunks.size(); i++) {
            assertEquals(i, chunks.get(i).chunkIndex());
            assertEquals(i, chunks.get(i).locator().paragraphIndex());
        }
    }

    private List<EpubChunk> extract(String body) throws IOException {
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
