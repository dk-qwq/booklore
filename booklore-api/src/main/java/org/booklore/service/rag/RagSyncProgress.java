package org.booklore.service.rag;

import lombok.extern.slf4j.Slf4j;
import org.booklore.model.entity.RagIndexStateEntity;
import org.booklore.model.enums.RagIndexStatus;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** One sync worker owns this snapshot. It is diagnostic data, never a restart checkpoint. */
@Slf4j
final class RagSyncProgress {
    private final String destination;
    private final ObjectMapper mapper;
    private final ObjectNode snapshot;
    private final Set<Long> previousFailures = new HashSet<>();
    private final Set<Long> interrupted = new HashSet<>();
    private int retries;
    private boolean reportedWriteError;

    RagSyncProgress(String destination, ObjectMapper mapper, String collection) {
        this.destination = destination;
        this.mapper = mapper;
        snapshot = mapper.createObjectNode();
        snapshot.put("pid", ProcessHandle.current().pid());
        snapshot.put("startedAt", System.currentTimeMillis());
        snapshot.put("collection", collection);
        snapshot.put("total", 0).put("changed", 0).put("skipped", 0).put("failed", 0).put("cleanupFailed", 0);
        snapshot.putArray("failedIds");
    }

    boolean enabled() {
        return destination != null && !destination.isBlank();
    }

    void start(Set<Long> ids, List<RagIndexStateEntity> history) {
        for (var state : history) {
            long id = state.getBookFileId();
            if (!ids.contains(id)) continue;
            if (state.getStatus() == RagIndexStatus.FAILED) previousFailures.add(id);
            if (state.getStatus() == RagIndexStatus.INDEXING) interrupted.add(id);
        }
        snapshot.put("total", ids.size());
        save("RUNNING");
    }

    void beginFile(long id) {
        previousFailures.remove(id);
        interrupted.remove(id);
        snapshot.put("fileId", id).put("fileName", "").put("fileStartedAt", System.currentTimeMillis());
        snapshot.put("reused", 0).put("chunks", 0).put("totalChunks", 0);
        save("INDEXING");
    }

    synchronized void summary(Path path, int level, int done, int total, Set<Integer> active) {
        snapshot.put("fileName", path.getFileName().toString());
        var summary = snapshot.putObject("summary");
        summary.put("level", level).put("completed", done).put("total", total);
        var groups = summary.putArray("active");
        for (int group : active) groups.add(group);
        save("INDEXING");
    }

    void extracted(Path path, int total) {
        extracted(path, total, 0);
    }

    void extracted(Path path, int total, int reused) {
        snapshot.put("reused", reused).put("chunks", reused);
        snapshot.remove("summary");
        snapshot.put("embeddingStartedAt", System.currentTimeMillis());
        snapshot.put("fileName", path.getFileName().toString()).put("totalChunks", total);
        save("INDEXING");
    }

    // Embedding workers can report retries while the sync thread acknowledges writes.
    synchronized void written(int count) {
        snapshot.put("chunks", count);
        save("INDEXING");
    }

    synchronized void retry() {
        retries++;
        save(snapshot.path("phase").asString("RUNNING"));
    }

    void endFile(int changed, int skipped, int failed, long id) {
        if (failed > snapshot.path("failed").asInt()) snapshot.withArray("failedIds").add(id);
        snapshot.put("changed", changed).put("skipped", skipped).put("failed", failed);
        snapshot.remove("fileId");
        snapshot.remove("summary");
        snapshot.remove("embeddingStartedAt");
        save("RUNNING");
    }

    void complete(int cleanupFailed) {
        snapshot.put("cleanupFailed", cleanupFailed);
        save("COMPLETE");
    }

    void abort() {
        save("ABORTED");
    }

    private void save(String phase) {
        if (!enabled()) return;
        snapshot.put("phase", phase).put("updatedAt", System.currentTimeMillis()).put("retries", retries);
        snapshot.put("previousFailures", previousFailures.size()).put("interrupted", interrupted.size());
        try {
            Path path = Path.of(destination).toAbsolutePath();
            Path temporary = Files.createTempFile(path.getParent(), "rag-progress-", ".tmp");
            try {
                Files.write(temporary, mapper.writeValueAsBytes(snapshot));
                Files.move(temporary, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                reportedWriteError = false;
            } finally {
                Files.deleteIfExists(temporary);
            }
        } catch (IOException | RuntimeException e) {
            if (!reportedWriteError) log.warn("Could not update RAG progress file: {}", e.getMessage());
            reportedWriteError = true;
        }
    }
}
