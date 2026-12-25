package org.booklore.service.rag;

import org.booklore.config.RagProperties;
import org.booklore.util.epub.EpubContentReader;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeVisitor;
import org.springframework.stereotype.Component;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class EpubChunkExtractor {
    private static final int ANCHOR_MIN = 24;
    private static final int ANCHOR_MAX = 80;
    private static final int CONTEXT_CHARS = 40;
    private static final int MAX_TITLE_CHARS = 120;

    private final RagProperties.Chunking chunking;
    private final TextChunkSplitter textChunkSplitter;

    private static final Pattern WORD = Pattern.compile("[^\\s\\p{Z}\\u200B]+");
    private static final Pattern ONLY_NUMBERING = Pattern.compile("[\\dIVXLCivxlc\\s.\\-–—]+");
    private static final Pattern GUTENBERG = Pattern.compile(
            "(?i)^\\*{3} *(START|END) OF (?:THE|THIS) PROJECT GUTENBERG E(?:BOOK|TEXT)\\b.*\\*{3}$");
    private static final Pattern CONTENTS = Pattern.compile("(?i)contents|table of contents|目 *[录錄]");
    private static final Pattern SKIP_TYPE = Pattern.compile("(?:^|\\s)(?:copyright-page|toc|cover)(?:\\s|$)");
    private static final Pattern CHAPTER_TYPE = Pattern.compile("(?:^|\\s)chapter(?:\\s|$)");

    public EpubChunkExtractor(RagProperties ragProperties, TextChunkSplitter textChunkSplitter) {
        this.chunking = ragProperties.chunking();
        this.textChunkSplitter = textChunkSplitter;
    }

    public List<EpubChunk> extract(Path path) {
        return extract(path, textChunkSplitter);
    }

    private List<EpubChunk> extract(Path path, TextChunkSplitter splitter) {

        List<EpubChunk> chunks = new ArrayList<>();
        for (BodySection group : extractBodySections(path)) {
            appendSemanticChunks(
                    group.spineIndex(), group.sectionHref(), group.chapterTitle(),
                    group.paragraphs(), group.section(),
                    splitter, chunks
            );
        }

        return chunks;
    }

    private void appendSemanticChunks(
            int spineIndex, String href, String chapterTitle,
            List<Paragraph> paragraphs, SectionText section,
            TextChunkSplitter splitter, List<EpubChunk> output) {

        String text = section.text();
        int capacity = chunking.chunkSize();
        List<TextSpan> spans = splitter.split(text, capacity, 0);
        validateSpans(section, spans, capacity);

        for (TextSpan span : spans) {
            String chunkText = text.substring(span.start(), span.end());

            ParagraphSpan first = section.paragraphAt(span.start());
            int paragraphIndex = first.paragraphIndex();
            Paragraph paragraph = paragraphs.get(paragraphIndex);

            int localStart = span.start() - first.start();
            int localEnd = Math.min(span.end(), first.end()) - first.start();
            Span piece = new Span(localStart, localEnd);

            EpubLocator locator = buildLocator(
                    spineIndex, href, chapterTitle, paragraphIndex, paragraph, piece
            );

            output.add(new EpubChunk(output.size(), chunkText, locator));
        }
    }

    private void validateSpans(SectionText section, List<TextSpan> spans, int capacity) {
        String text = section.text();
        if (spans == null) {
            throw new IllegalStateException("Missing splitter ranges");
        }
        int previousEnd = 0;
        for (TextSpan span : spans) {
            if (span == null || span.start() < previousEnd || span.start() >= span.end()
                    || span.end() > text.length()) {
                throw new IllegalStateException("Invalid or out-of-order splitter range: " + span);
            }
            int start = span.start();
            int end = span.end();
            if (Character.isLowSurrogate(text.charAt(start)) || Character.isHighSurrogate(text.charAt(end - 1))) {
                throw new IllegalStateException("Splitter cut a surrogate pair: " + span);
            }
            if (text.codePointCount(start, end) > capacity) {
                throw new IllegalStateException("Splitter exceeded capacity: " + span);
            }
            // The splitter can trim whitespace, but must cover every other character.
            if (!text.substring(previousEnd, start).isBlank()) {
                throw new IllegalStateException("Missing text before splitter range: " + span);
            }
            section.paragraphAt(start);
            section.paragraphAt(end - 1);
            previousEnd = end;
        }
        if (!text.substring(previousEnd).isBlank()) {
            throw new IllegalStateException("Missing text after splitter offset " + previousEnd);
        }
    }

    // Keep the original paragraphs for buildLocator. Their indexes are local to this spine.
    record BodySection(int spineIndex, String sectionHref, String chapterTitle,
                       SectionText section, List<Paragraph> paragraphs) {
    }

    List<BodySection> extractBodySections(Path epubPath) {
        var collector = new BodyCollector();
        readSpines(epubPath, true, collector::read);
        return requireText(epubPath, collector.sections);
    }

    private static <T> List<T> requireText(Path epubPath, List<T> items) {
        if (items.isEmpty()) {
            throw new EpubContentReader.EpubReadException("No extractable text in EPUB: " + epubPath);
        }
        return List.copyOf(items);
    }

    private record Spine(int index, String href, String title, List<Paragraph> paragraphs) {
    }

    private void readSpines(Path epubPath, boolean groupBody, Consumer<Spine> reader) {
        Objects.requireNonNull(epubPath, "epubPath");
        var file = epubPath.toFile();
        if (!file.isFile()) {
            throw new EpubContentReader.EpubReadException("EPUB not found: " + epubPath);
        }

        int spineSize = EpubContentReader.getSpineSize(file);
        if (spineSize <= 0) {
            throw new EpubContentReader.EpubReadException("EPUB has no spine: " + epubPath);
        }
        List<String> hrefs = EpubContentReader.getAllSpineItemHrefs(file);

        for (int spineIndex = 0; spineIndex < spineSize; spineIndex++) {
            String html = EpubContentReader.getSpineItemContent(file, spineIndex);
            if (html.isBlank()) {
                continue;
            }

            Document doc = Jsoup.parse(html);
            doc.select("script, style, iframe, object, svg, rt, rp").remove();
            // Navigation contributes no paragraph numbers, but separates adjacent body groups.
            if (groupBody) doc.select("nav").empty();
            else doc.select("nav").remove();
            String href = spineIndex < hrefs.size() ? hrefs.get(spineIndex) : null;
            // The grouped path picks up each heading in order, ignoring headings inside excluded blocks.
            String title = groupBody ? documentTitle(doc, spineIndex) : chapterTitleFrom(doc, spineIndex);
            reader.accept(new Spine(spineIndex, href, title, extractParagraphs(doc, groupBody)));
        }
    }

    // One collector per book: a Gutenberg header or licence can span multiple XHTML files.
    private final class BodyCollector {
        private final List<BodySection> sections = new ArrayList<>();
        private boolean started;
        private boolean ended;

        void read(Spine spine) {
            if (ended) return;
            var paragraphs = spine.paragraphs();
            var group = new ArrayList<BodyParagraph>();
            String title = spine.title();
            for (int i = 0; i < paragraphs.size(); i++) {
                var paragraph = paragraphs.get(i);
                String text = paragraph.text();
                Matcher marker = GUTENBERG.matcher(text);
                boolean declaration = marker.matches();
                if (paragraph.boundaryBefore() || paragraph.kind() != Kind.BODY || declaration) {
                    flush(spine, title, paragraphs, group);
                }
                if (declaration) {
                    if (marker.group(1).equalsIgnoreCase("END")) {
                        ended = true;
                        return;
                    }
                    if (!started) {
                        sections.clear();
                        started = true;
                    }
                } else if (paragraph.kind() == Kind.HEADING && isUsableTitle(text)) {
                    title = text;
                } else if (paragraph.kind() == Kind.BODY) {
                    group.add(new BodyParagraph(i, text));
                }
            }
            flush(spine, title, paragraphs, group);
        }

        private void flush(Spine spine, String title, List<Paragraph> paragraphs, List<BodyParagraph> group) {
            if (group.isEmpty()) return;
            sections.add(new BodySection(spine.index(), spine.href(), title, SectionText.join(group), paragraphs));
            group.clear();
        }
    }

    private Set<Element> excludedBlocks(Document doc) {
        Set<Element> excluded = new HashSet<>(doc.select(
                "nav, [role=doc-toc], [role=doc-cover], #pg-header, #pg-footer, .pg-boilerplate"));
        for (var element : doc.select("[epub:type]")) {
            if (SKIP_TYPE.matcher(element.attr("epub:type")).find()) excluded.add(element);
        }
        // Some Gutenberg editions use an unmarked link table immediately after a Contents heading.
        for (var heading : doc.select("h1, h2, h3, h4, h5, h6")) {
            var next = heading.nextElementSibling();
            if (next != null && next.is("table, ol, ul") && CONTENTS.matcher(heading.text()).matches()
                    && next.selectFirst("a[href]") != null) {
                excluded.add(heading);
                excluded.add(next);
            }
        }
        return excluded;
    }

    private List<Paragraph> extractParagraphs(Document doc, boolean groupBody) {
        Set<Element> excluded = groupBody ? excludedBlocks(doc) : Set.of();
        List<Paragraph> paragraphs = new ArrayList<>();
        // Flush on both edges so direct text around nested blocks stays in reading order.
        doc.body().traverse(new NodeVisitor() {
            private final StringBuilder raw = new StringBuilder();
            private int excludedDepth;
            private int headingDepth;
            private boolean boundaryBefore;

            @Override
            public void head(Node node, int depth) {
                if (node instanceof TextNode textNode) {
                    raw.append(textNode.getWholeText());
                } else if (node.nodeName().equals("br")) {
                    raw.append('\n');
                } else if (node instanceof Element element) {
                    blockEdge(element, 1);
                }
            }

            @Override
            public void tail(Node node, int depth) {
                if (node instanceof Element element) blockEdge(element, -1);
            }

            // Flush under the previous context before entering (+1) or leaving (-1) a block.
            private void blockEdge(Element element, int delta) {
                if (!element.isBlock()) return;
                flush();
                if (!groupBody) return;
                boolean skip = excluded.contains(element);
                boolean heading = isHeading(element);
                if (skip) excludedDepth += delta;
                if (heading) headingDepth += delta;
                if (skip || heading || element.hasClass("chapter") || element.attr("role").equals("doc-chapter")
                        || CHAPTER_TYPE.matcher(element.attr("epub:type")).find()) {
                    boundaryBefore = true;
                }
            }

            private boolean isHeading(Element element) {
                return switch (element.normalName()) {
                    case "h1", "h2", "h3", "h4", "h5", "h6" -> true;
                    default -> false;
                };
            }

            private void flush() {
                if (raw.codePoints().anyMatch(Character::isLetterOrDigit)) {
                    Kind kind = excludedDepth > 0 ? Kind.EXCLUDED : headingDepth > 0 ? Kind.HEADING : Kind.BODY;
                    paragraphs.add(normalizeParagraph(raw.toString(), kind, boundaryBefore));
                    boundaryBefore = false;
                }
                raw.setLength(0);
            }
        });
        return List.copyOf(paragraphs);
    }

    private Paragraph normalizeParagraph(String raw, Kind kind, boolean boundaryBefore) {
        StringBuilder text = new StringBuilder();
        BitSet breaks = new BitSet();
        Matcher words = WORD.matcher(raw);
        int previousEnd = 0;
        while (words.find()) {
            if (!text.isEmpty()) {
                String separator = raw.substring(previousEnd, words.start());
                if (!separator.replace("\u200B", "").isEmpty()) {
                    text.append(' ');
                }
                // Foliate searches original text nodes. An anchor cannot span a rewritten gap.
                if (!separator.equals(" ")) {
                    breaks.set(text.length());
                }
            }
            text.append(words.group());
            previousEnd = words.end();
        }
        return new Paragraph(text.toString(), breaks, kind, boundaryBefore);
    }

    private EpubLocator buildLocator(int spineIndex, String href, String chapterTitle, int paragraphIndex,
                                     Paragraph paragraph, Span piece) {
        String text = paragraph.text();
        Span anchor = pickAnchor(paragraph, piece);
        int before = anchor.start();
        int after = anchor.end();
        for (int i = 0; i < CONTEXT_CHARS && before > 0; i++) {
            before = text.offsetByCodePoints(before, -1);
        }
        for (int i = 0; i < CONTEXT_CHARS && after < text.length(); i++) {
            after = text.offsetByCodePoints(after, 1);
        }
        return new EpubLocator(spineIndex, href, chapterTitle, paragraphIndex, piece.start(), piece.end(),
                anchor.slice(text), text.substring(before, anchor.start()).strip(),
                text.substring(anchor.end(), after).strip());
    }

    private Span pickAnchor(Paragraph paragraph, Span piece) {
        String text = paragraph.text();
        int start = piece.start();
        Span longest = piece;
        int longestLength = 0;
        while (start < piece.end()) {
            int nextBreak = paragraph.breaks().nextSetBit(start + 1);
            int end = nextBreak < 0 ? piece.end() : Math.min(piece.end(), nextBreak);
            int contentEnd = text.charAt(end - 1) == ' ' ? end - 1 : end;
            int length = text.codePointCount(start, contentEnd);
            if (length >= ANCHOR_MIN) {
                if (length > ANCHOR_MAX) {
                    contentEnd = text.offsetByCodePoints(start, ANCHOR_MAX);
                    int space = text.substring(start, contentEnd).lastIndexOf(' ');
                    if (space >= 0 && text.codePointCount(start, start + space) >= ANCHOR_MIN) {
                        contentEnd = start + space;
                    }
                }
                return new Span(start, contentEnd);
            }
            if (length > longestLength) {
                longest = new Span(start, contentEnd);
                longestLength = length;
            }
            start = end;
        }
        return longest;
    }

    String extractChapterTitle(String html, int spineIndex) {
        if (html == null || html.isBlank()) {
            return fallbackTitle(spineIndex);
        }
        return chapterTitleFrom(Jsoup.parse(html), spineIndex);
    }

    private String chapterTitleFrom(Document doc, int spineIndex) {
        for (String tag : List.of("h1", "h2", "h3")) {
            for (Element heading : doc.select(tag)) {
                String candidate = normalizeParagraph(heading.text(), Kind.HEADING, false).text();
                if (isUsableTitle(candidate)) {
                    return candidate;
                }
            }
        }
        return documentTitle(doc, spineIndex);
    }

    private String documentTitle(Document doc, int spineIndex) {
        String title = normalizeParagraph(doc.title(), Kind.HEADING, false).text();
        return isUsableTitle(title) ? title : fallbackTitle(spineIndex);
    }

    private boolean isUsableTitle(String title) {
        return !title.isEmpty()
                && title.length() <= MAX_TITLE_CHARS
                && !ONLY_NUMBERING.matcher(title).matches();
    }

    private String fallbackTitle(int spineIndex) {
        return "阅读顺序第 " + (spineIndex + 1) + " 节";
    }

    private enum Kind {BODY, HEADING, EXCLUDED}

    private record Paragraph(String text, BitSet breaks, Kind kind, boolean boundaryBefore) {
    }

    private record Span(int start, int end) {
        String slice(String text) {
            return text.substring(start, end);
        }
    }
}
