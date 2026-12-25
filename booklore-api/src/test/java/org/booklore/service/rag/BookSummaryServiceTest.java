package org.booklore.service.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BookSummaryServiceTest {
    @Test
    void snapshotShowsGroupsOnlyDuringSummary(@TempDir Path dir) throws IOException {
        var file = dir.resolve("progress.json");
        var mapper = new ObjectMapper();
        var progress = new RagSyncProgress(file.toString(), mapper, "test");
        var book = Path.of("book.epub");
        progress.beginFile(103);
        progress.summary(book, 2, 3, 7, Set.of(4));
        var run = mapper.readTree(file.toFile());
        assertEquals("book.epub", run.path("fileName").asString());
        assertEquals(2, run.at("/summary/level").asInt());
        assertEquals(4, run.at("/summary/active/0").asInt());
        assertEquals(3, run.at("/summary/completed").asInt());
        assertEquals(7, run.at("/summary/total").asInt());
        progress.extracted(book, 100);
        run = mapper.readTree(file.toFile());
        assertFalse(run.has("summary"));
        assertTrue(run.has("embeddingStartedAt"));
        progress.endFile(1, 0, 0, 103);
        progress.beginFile(104);
        progress.summary(book, 1, 0, 1, Set.of(1));
        progress.endFile(1, 0, 1, 104);
        assertFalse(mapper.readTree(file.toFile()).has("summary"));
    }

    @Test
    void reportsActiveGroupsAndKeepsOrderWhenSecondGroupFinishesFirst() {
        var releaseFirst = new CountDownLatch(1);
        var started = new CountDownLatch(2);
        var running = new AtomicInteger();
        var peak = new AtomicInteger();
        SummaryModel join = inputs -> {
            peak.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                started.countDown();
                assertTrue(started.await(5, TimeUnit.SECONDS));
                if (inputs.getFirst().equals("0")) assertTrue(releaseFirst.await(5, TimeUnit.SECONDS));
                return String.join("", inputs);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            } finally {
                running.decrementAndGet();
            }
        };
        var leaves = IntStream.range(0, 7).mapToObj(i -> original(i, "" + i)).toList();
        var events = new ArrayList<String>();
        var result = new BookSummaryService(join, 2, 2).expandWithSummaries(leaves,
                (level, done, total, active) -> {
                    events.add(level + ":" + done + "/" + total + active);
                    if (level == 1 && done == 1) releaseFirst.countDown();
                });
        assertEquals(2, peak.get());
        assertEquals("1:0/3[1, 2]", events.getFirst());
        assertEquals("1:1/3[1, 3]", events.get(1));
        assertTrue(events.contains("2:0/2[1, 2]"));
        assertEquals("3:1/1[]", events.getLast());
        assertEquals("0123456", result.getLast().text());
        assertThrows(IllegalArgumentException.class, () -> new BookSummaryService(join, 2, 0));
    }

    private final SummaryModel model = mock();
    private final BookSummaryService service = new BookSummaryService(model, 2);

    private EpubChunk original(int i, String text) {
        return new EpubChunk(i, text, new EpubLocator(i, "ch" + i + ".xhtml",
                "Chapter " + i, i + 1, 2, 2 + text.length(), text, "前", "后"));
    }

    @Test
    void sortsLeavesAndAppendsEachNewSummaryOnceInRoundOrder() {
        var a = original(0, "A");
        var b = original(1, "B");
        var c = original(2, "C");
        var d = original(3, "D");
        var e = original(4, "E");
        when(model.summarize(List.of("A", "B"))).thenReturn("开端");
        when(model.summarize(List.of("C", "D"))).thenReturn("转折");
        when(model.summarize(List.of("开端", "转折"))).thenReturn("前四段");
        when(model.summarize(List.of("前四段", "E"))).thenReturn("全书");

        var result = service.expandWithSummaries(List.of(e, a, d, b, c));

        assertEquals(List.of(a, b, c, d, e,
                new EpubChunk(5, "开端", a.locator(), 1),
                new EpubChunk(6, "转折", c.locator(), 1),
                new EpubChunk(7, "前四段", a.locator(), 2),
                new EpubChunk(8, "全书", a.locator(), 3)), result);
        assertTrue(result.subList(0, 5).stream().allMatch(chunk -> chunk.level() == 0));
        verify(model, times(4)).summarize(anyList());
    }

    @Test
    void singleLeafGetsOneSummaryAndNumberingRestartsForEachBook() {
        when(model.summarize(List.of("原文"))).thenReturn("概括");
        var leaf = original(0, "原文");
        for (int run = 0; run < 2; run++) {
            assertEquals(List.of(leaf, new EpubChunk(1, "概括", leaf.locator(), 1)),
                    service.expandWithSummaries(List.of(leaf)));
        }
        verify(model, times(2)).summarize(List.of("原文"));
    }

    @Test
    void summarizesPartialGroupsOfTwoInsteadOfCarryingBothLeaves() {
        var groups = new ArrayList<List<String>>();
        SummaryModel join = inputs -> {
            groups.add(List.copyOf(inputs));
            return String.join("", inputs);
        };
        var leaves = IntStream.range(0, 6).mapToObj(i -> original(i, String.valueOf((char) ('A' + i)))).toList();
        var result = new BookSummaryService(join, 4).expandWithSummaries(leaves);
        assertEquals(List.of(List.of("A", "B", "C", "D"), List.of("E", "F"), List.of("ABCD", "EF")), groups);
        assertEquals(List.of(new EpubChunk(6, "ABCD", leaves.getFirst().locator(), 1),
                new EpubChunk(7, "EF", leaves.get(4).locator(), 1),
                new EpubChunk(8, "ABCDEF", leaves.getFirst().locator(), 2)), result.subList(6, result.size()));
    }

    @Test
    void fourWayGroupingCountsOnlyNewNodes() {
        var groups = new ArrayList<Integer>();
        SummaryModel fake = inputs -> {
            groups.add(inputs.size());
            return "摘要" + groups.size();
        };
        var leaves = IntStream.range(0, 234).mapToObj(i -> original(i, "段" + i)).toList();
        var result = new BookSummaryService(fake, 4).expandWithSummaries(leaves);
        assertEquals(313, result.size());
        assertEquals(79, groups.size());
        assertTrue(groups.stream().allMatch(size -> size >= 2 && size <= 4));
        int index = 0;
        int[] counts = {234, 59, 15, 4, 1};
        for (int level = 0; level < counts.length; level++) {
            for (int j = 0; j < counts[level]; j++, index++) {
                assertEquals(index, result.get(index).chunkIndex());
                assertEquals(level, result.get(index).level());
            }
        }
    }

    @Test
    void rejectsInvalidGroupsAndNonLeafOrBrokenInputBeforeCallingModel() {
        assertThrows(IllegalArgumentException.class, () -> new BookSummaryService(model, 1));
        var a = original(0, "A");
        assertThrows(IllegalArgumentException.class, () -> service.expandWithSummaries(List.of()));
        assertThrows(IllegalArgumentException.class, () -> service.expandWithSummaries(List.of(a, a)));
        assertThrows(IllegalArgumentException.class, () -> service.expandWithSummaries(List.of(a, original(2, "C"))));
        assertThrows(IllegalArgumentException.class, () ->
                service.expandWithSummaries(List.of(new EpubChunk(0, "旧摘要", a.locator(), 1))));
        verifyNoInteractions(model);
    }

    @Test
    void rejectsEmptyModelOutputEvenAfterASuccessfulRound() {
        when(model.summarize(List.of("A", "B"))).thenReturn("开端");
        when(model.summarize(List.of("开端", "C"))).thenReturn("  ", (String) null);
        var leaves = List.of(original(0, "A"), original(1, "B"), original(2, "C"));
        assertThrows(IllegalStateException.class, () -> service.expandWithSummaries(leaves));
        assertThrows(IllegalStateException.class, () -> service.expandWithSummaries(leaves));
        verify(model, times(2)).summarize(List.of("开端", "C"));
    }
}
