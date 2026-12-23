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
import java.util.List;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class EpubChunkExtractor {
    private static final int ANCHOR_MIN = 24;
    private static final int ANCHOR_MAX = 80;
    private static final int CONTEXT_CHARS = 40;
    private static final int MAX_TITLE_CHARS = 120;

    private final RagProperties.Chunking chunking;

    private static final Pattern WORD = Pattern.compile("[^\\s\\p{Z}\\u200B]+");
    private static final Pattern ONLY_NUMBERING = Pattern.compile("[\\dIVXLCivxlc\\s.\\-–—]+");

    public EpubChunkExtractor(RagProperties ragProperties) {
        chunking = ragProperties.chunking();
    }

    public List<EpubChunk> extract(Path epubPath) {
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

        List<EpubChunk> chunks = new ArrayList<>();
        for (int spineIndex = 0; spineIndex < spineSize; spineIndex++) {
            String html = EpubContentReader.getSpineItemContent(file, spineIndex);
            if (html.isBlank()) {
                continue;
            }

            Document doc = Jsoup.parse(html);
            doc.select("script, style, nav, iframe, object, svg, rt, rp").remove();
            String href = spineIndex < hrefs.size() ? hrefs.get(spineIndex) : null;
            String chapterTitle = chapterTitleFrom(doc, spineIndex);
            List<Paragraph> paragraphs = extractParagraphs(doc);
            for (int i = 0; i < paragraphs.size(); i++) {
                Paragraph paragraph = paragraphs.get(i);
                for (Span piece : splitParagraph(paragraph.text())) {
                    EpubLocator locator = buildLocator(spineIndex, href, chapterTitle, i, paragraph, piece);
                    chunks.add(new EpubChunk(chunks.size(), piece.slice(paragraph.text()), locator));
                }
            }
        }

        if (chunks.isEmpty()) {
            throw new EpubContentReader.EpubReadException("No extractable text in EPUB: " + epubPath);
        }
        return List.copyOf(chunks);
    }

    private List<Paragraph> extractParagraphs(Document doc) {
        List<Paragraph> paragraphs = new ArrayList<>();
        // Flush on both edges so direct text around nested blocks stays in reading order.
        doc.body().traverse(new NodeVisitor() {
            private final StringBuilder raw = new StringBuilder();

            @Override
            public void head(Node node, int depth) {
                if (node instanceof TextNode textNode) {
                    raw.append(textNode.getWholeText());
                } else if (node.nodeName().equals("br")) {
                    raw.append('\n');
                } else if (node instanceof Element element && element.isBlock()) {
                    flush();
                }
            }

            @Override
            public void tail(Node node, int depth) {
                if (node instanceof Element element && element.isBlock()) {
                    flush();
                }
            }

            private void flush() {
                if (raw.codePoints().anyMatch(Character::isLetterOrDigit)) {
                    paragraphs.add(normalizeParagraph(raw.toString()));
                }
                raw.setLength(0);
            }
        });
        return paragraphs;
    }

    private Paragraph normalizeParagraph(String raw) {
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
        return new Paragraph(text.toString(), breaks);
    }

    private List<Span> splitParagraph(String text) {
        List<Span> pieces = new ArrayList<>();
        int start = 0;
        while (start < text.length()) {
            int end = chunkEnd(text, start);
            int contentEnd = text.charAt(end - 1) == ' ' ? end - 1 : end;

            if (contentEnd <= start) {
                start = end;
                continue;
            }

            pieces.add(new Span(start, contentEnd));
            if (end == text.length()) {
                break;
            }

            int length = text.codePointCount(start, contentEnd);
            int overlap = Math.min(chunking.overlap(), length - 1);

            int next = text.offsetByCodePoints(contentEnd, -overlap);


            while (next < text.length() && text.charAt(next) == ' ') {
                next++;
            }
            start = next;
        }
        return pieces;
    }

    private int chunkEnd(String text, int start) {

        int minChunkChars = Math.max(
                chunking.overlap(),
                Math.min(200, chunking.chunkSize() - 1)
        );

        int lastSentence = -1;
        int lastSpace = -1;
        int end = start;
        for (int count = 1; count <= chunking.chunkSize() && end < text.length(); count++) {
            int codePoint = text.codePointAt(end);
            end += Character.charCount(codePoint);
            if (count <= minChunkChars) {
                continue;
            }
            if (".。!！?？".indexOf(codePoint) >= 0) {
                lastSentence = end;
            } else if (codePoint == ' ') {
                lastSpace = end;
            }
        }
        if (end == text.length()) {
            return end;
        }
        if (lastSentence >= 0) {
            return lastSentence;
        }
        return lastSpace >= 0 ? lastSpace : end;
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
                String candidate = normalizeParagraph(heading.text()).text();
                if (isUsableTitle(candidate)) {
                    return candidate;
                }
            }
        }
        String title = normalizeParagraph(doc.title()).text();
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

    private record Paragraph(String text, BitSet breaks) {
    }

    private record Span(int start, int end) {
        String slice(String text) {
            return text.substring(start, end);
        }
    }
}
