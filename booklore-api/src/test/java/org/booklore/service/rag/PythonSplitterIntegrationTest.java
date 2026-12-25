package org.booklore.service.rag;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "RUN_RAG_SPLITTER_TESTS", matches = "true")
@SpringJUnitConfig(classes = SplitterTestConfig.class, initializers = ConfigDataApplicationContextInitializer.class)
class PythonSplitterIntegrationTest {
    @Autowired TextChunkSplitter worker;

    @TempDir Path dir;
    @Autowired EpubChunkExtractor extractor;

    @Test
    void pythonOffsetsCanBeUsedDirectlyByJava() throws Exception {
        String text = "甲😀乙\n\n尾段";
        assertEquals(List.of(new TextSpan(0, 4), new TextSpan(6, 8)), worker.split(text, 3, 0));
        assertEquals(List.of(new TextSpan(0, 8)), worker.split(text, 768, 0));
        String longText = "甲📖乙。".repeat(550);
        var spans = worker.split(longText, 768, 0);
        assertTrue(spans.size() >= 3);
        int position = 0;
        for (var span : spans) {
            assertEquals(position, span.start());
            assertTrue(span.end() > position);
            assertTrue(longText.codePointCount(position, span.end()) <= 768);
            assertFalse(Character.isLowSurrogate(longText.charAt(position)));
            position = span.end();
        }
        assertEquals(longText.length(), position);
    }

    @Test
    void sameEpubKeepsDialogueTogetherWithoutJoiningChapters() throws Exception {
        var path = RagEpubFixture.write(dir,
                "<p>白兔掏出了什么？</p><p>一块怀表。</p>",
                "<p>他们接着去了哪里？</p><p>兔子洞。</p>");
        var b = extractor.extract(path);
        assertEquals(List.of("白兔掏出了什么？\n\n一块怀表。", "他们接着去了哪里？\n\n兔子洞。"),
                b.stream().map(EpubChunk::text).toList());
        for (int i = 0; i < b.size(); i++) {
            assertEquals(i, b.get(i).chunkIndex());
            assertEquals(i, b.get(i).locator().spineIndex());
            assertEquals(0, b.get(i).locator().paragraphIndex());
        }
    }
}
