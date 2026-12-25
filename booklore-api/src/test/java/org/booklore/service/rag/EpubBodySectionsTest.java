package org.booklore.service.rag;

import org.booklore.util.epub.EpubContentReader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class EpubBodySectionsTest {
    private final EpubChunkExtractor extractor = new EpubChunkExtractor(RagTestProperties.gemini("test"),
            (text, capacity, overlap) -> List.of(new TextSpan(0, text.length())));
    @TempDir Path dir;

    private List<EpubChunkExtractor.BodySection> read(String... bodies) throws IOException {
        return extractor.extractBodySections(RagEpubFixture.write(dir, bodies));
    }

    private List<String> texts(List<EpubChunkExtractor.BodySection> groups) {
        return groups.stream().map(group -> group.section().text()).toList();
    }

    @Test
    void keepsOriginalIndexesAndUtf16OffsetsAfterHeadingAndDecoration() throws IOException {
        var groups = read("<nav>目录</nav><h1>出发</h1><p>甲😀乙</p><p>* * *</p><p>走！</p><p>好。</p>");
        assertEquals(List.of("甲😀乙\n\n走！\n\n好。"), texts(groups));
        var group = groups.getFirst();
        assertEquals("出发", group.chapterTitle());
        assertEquals(0, group.spineIndex());
        assertTrue(group.sectionHref().endsWith("ch0.xhtml"));
        assertEquals(List.of(new ParagraphSpan(1, 0, 4), new ParagraphSpan(2, 6, 8),
                new ParagraphSpan(3, 10, 12)), group.section().paragraphs());
    }

    @Test
    void ignoresMarkedBlocksButCountsTheirParagraphs() throws IOException {
        var groups = read("""
                <p>甲</p>
                <section epub:type="frontmatter copyright-page"><div><h2>版权</h2><p>声明</p></div></section>
                <p>版权这个词也会出现在小说里。</p>
                <div role="doc-toc"><p>目录项</p></div><p>7</p>
                <nav><p>ignored</p></nav><p>丁</p>
                """);
        assertEquals(List.of("甲", "版权这个词也会出现在小说里。", "7", "丁"), texts(groups));
        assertEquals("Chapter 0", groups.get(1).chapterTitle());
        assertEquals(List.of(0, 3, 5, 6), groups.stream()
                .map(g -> g.section().paragraphAt(0).paragraphIndex()).toList());
    }

    @Test
    void headingsAndExplicitChapterEdgesSplitWithinASpine() throws IOException {
        var groups = read("""
                <h1>起点</h1><p>第一段</p><h2>终点</h2><p>第二段</p>
                <section epub:type="chapter"><p>新章节</p></section><p>后记</p>
                """, "<p>另一篇</p>");
        assertEquals(List.of("第一段", "第二段", "新章节", "后记", "另一篇"), texts(groups));
        assertEquals("起点", groups.getFirst().chapterTitle());
        assertEquals("终点", groups.get(1).chapterTitle());
        assertEquals(1, groups.getLast().spineIndex());
        assertEquals(0, groups.getLast().section().paragraphAt(0).paragraphIndex());
    }

    @Test
    void retainsDirectTextAndInlineFormattingInReadingOrder() throws IOException {
        var groups = read("""
                <div>Before <i>the</i> chapter<div>Nested</div>
                <p>One&#160;two<br/>The Rabbit <em>took a watch</em>.</p>After</div>
                <div>𠀀</div><script>skip me</script>
                """);
        assertEquals(List.of("Before the chapter\n\nNested\n\nOne two The Rabbit took a watch.\n\nAfter\n\n𠀀"),
                texts(groups));
    }

    @Test
    void boundsGutenbergBookAcrossSpinesAndDoesNotLeakState() throws IOException {
        var groups = read("<p>machine header</p>",
                "<div id='pg-header'><p>*** START OF THE PROJECT GUTENBERG EBOOK ALICE ***</p></div>"
                        + "<h2>Contents</h2><table><tr><td><a href='#ch1'>chapter 1</a></td></tr></table>",
                "<h2 id='ch1'>Chapter One</h2><p>正文</p><p>提到 Project Gutenberg 不应被删。</p>",
                "<p>结尾</p><div id='pg-footer'><p>*** END OF THIS PROJECT GUTENBERG EBOOK ALICE ***</p></div>",
                "<p>licence in a later document</p>");
        assertEquals(List.of("正文\n\n提到 Project Gutenberg 不应被删。", "结尾"), texts(groups));
        assertEquals(2, groups.getFirst().spineIndex());
        assertEquals(List.of("第二本书"), texts(read("<p>第二本书</p>")));
    }

    @Test
    void skipsLinkedContentsWithoutRenumberingTheRestOfTheDocument() throws IOException {
        var groups = read("""
                <h2>目录</h2><ol><li><a href="#one">第一章</a></li></ol>
                <p>开始</p><h5>THE END</h5>
                """);
        assertEquals(List.of("开始"), texts(groups));
        assertEquals(2, groups.getFirst().section().paragraphAt(0).paragraphIndex());
        assertEquals("Chapter 0", groups.getFirst().chapterTitle());
    }

    @Test
    void retainsOrdinaryTablesAndExcludesHeadingFromChunks() throws IOException {
        var path = RagEpubFixture.write(dir, "<h1>价格</h1><table><tr><td>12</td></tr></table><p>元</p>");
        assertEquals(List.of("12\n\n元"), texts(extractor.extractBodySections(path)));
        assertEquals(List.of("12\n\n元"), extractor.extract(path).stream().map(EpubChunk::text).toList());
    }

    @Test
    void failsWhenWholeBookHasNoBody() throws IOException {
        var path = RagEpubFixture.write(dir, "<h1>目录</h1><nav>章节</nav>",
                "<section epub:type='copyright-page'><p>Copyright</p></section>");
        assertThrows(EpubContentReader.EpubReadException.class, () -> extractor.extractBodySections(path));
    }
}
