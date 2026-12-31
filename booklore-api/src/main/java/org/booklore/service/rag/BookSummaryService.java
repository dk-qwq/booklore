package org.booklore.service.rag;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

@Service
public class BookSummaryService {
    record Group(int level, int number) {}
    static final ScopedValue<Group> CURRENT_GROUP = ScopedValue.newInstance();

    private final SummaryModel model;
    private final int groupSize;
    private final int concurrency;
    private final Semaphore permits;

    @FunctionalInterface
    interface Progress {
        void update(int level, int completed, int total, Set<Integer> active);
    }

    BookSummaryService(SummaryModel model, int groupSize) {
        this(model, groupSize, 1);
    }

    @Autowired
    public BookSummaryService(SummaryModel model, @Value("${rag.summary.group-size:4}") int groupSize,
                              @Value("${rag.summary.concurrency:4}") int concurrency) {
        if (concurrency < 1) throw new IllegalArgumentException("summary concurrency must be positive");
        this.concurrency = concurrency;
        this.permits = new Semaphore(concurrency, true);

        if (groupSize < 2) {
            throw new IllegalArgumentException(
                    "groupSize must be greater than or equal to 2"
            );
        }

        this.model = model;
        this.groupSize = groupSize;
    }

    String recipe() {
        return "tree-v1/" + groupSize + "/" + model.recipe();
    }

    public List<EpubChunk> expandWithSummaries(List<EpubChunk> chunks) {
        return expandWithSummaries(chunks, (level, completed, total, active) -> {});
    }

    List<EpubChunk> expandWithSummaries(List<EpubChunk> chunks, Progress progress) {
        return expandWithSummaries(0, chunks, progress);
    }

    List<EpubChunk> expandWithSummaries(long bookFileId, List<EpubChunk> chunks, Progress progress) {
        if (chunks == null || chunks.isEmpty()) {
            throw new IllegalArgumentException(
                    "chunks must not be null or empty"
            );
        }
        for (EpubChunk chunk : chunks) {
            if (chunk == null) {
                throw new IllegalArgumentException("Exist chunk is null");
            }
        }

        chunks = new ArrayList<>(chunks);
        chunks.sort(Comparator.comparingInt(EpubChunk::chunkIndex));
        for (int i = 0; i < chunks.size(); i++) {
            EpubChunk chunk = chunks.get(i);
            if (chunk.chunkIndex() != i || chunk.level() != 0) {
                throw new IllegalArgumentException("chunk " + i + " is invalid");
            }
        }

        List<EpubChunk> result = new ArrayList<>(chunks);

        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            List<EpubChunk> current = chunks;
            for (int level = 1; ; level++) {
                // A lone tail passes through unchanged unless it is the entire book.
                boolean carry = current.size() > 1 && current.size() % groupSize == 1;
                int total = Math.ceilDiv(current.size(), groupSize) - (carry ? 1 : 0);
                var next = summarizeLevel(bookFileId, current, level, result.size(), total, executor, progress);
                result.addAll(next);
                if (carry) next.add(current.getLast());
                if (next.size() == 1) return result;
                current = next;
            }
        }
    }

    private List<EpubChunk> summarizeLevel(long bookFileId, List<EpubChunk> input, int level, int base, int total,
                                          ExecutorService executor, Progress progress) {
        var completions = new ExecutorCompletionService<EpubChunk>(executor);
        var ordered = new EpubChunk[total];
        var active = new TreeSet<Integer>();
        Runnable onRetry = RagHttpRetry.ON_RETRY.orElse(() -> {});
        int submitted = 0;
        try {
            for (int done = 0; ; done++) {
                while (submitted < total && active.size() < concurrency) {
                    int index = submitted++;
                    int start = index * groupSize;
                    var group = input.subList(start, start + Math.min(groupSize, input.size() - start));
                    active.add(index + 1);
                    completions.submit(() -> {
                        // Concurrent books share the same model request limit.
                        permits.acquire();
                        try {
                            return ScopedValue.where(CURRENT_GROUP, new Group(level, index + 1))
                                    .where(RagHttpRetry.ON_RETRY, onRetry)
                                    .call(() -> summarize(bookFileId, group, base + index, level));
                        } finally {
                            permits.release();
                        }
                    });
                }
                progress.update(level, done, total, new TreeSet<>(active));
                if (done == total) return new ArrayList<>(Arrays.asList(ordered));
                var chunk = completions.take().get();
                int index = chunk.chunkIndex() - base;
                ordered[index] = chunk;
                active.remove(index + 1);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Summary generation interrupted", e);
        } catch (ExecutionException e) {
            if (e.getCause() instanceof RuntimeException failure) throw failure;
            throw new IllegalStateException("Summary generation failed", e.getCause());
        } finally {
            if (!active.isEmpty()) executor.shutdownNow();
        }
    }

    private EpubChunk summarize(long bookFileId, List<EpubChunk> chunks, int chunkIndex, int level) {
        EpubLocator locator = chunks.getFirst().locator();
        var inputs = chunks.stream().map(EpubChunk::text).toList();
        String summary = bookFileId == 0 ? model.summarize(inputs) : model.summarize(bookFileId, inputs);

        if (summary == null || summary.isBlank()) {
            throw new IllegalStateException(
                    "SummaryModel returned null or blank"
            );
        }

        return new EpubChunk(
                chunkIndex, summary, locator, level
        );
    }
}
