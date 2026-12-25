package org.booklore.service.rag;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.*;

@Timeout(15)
@EnabledIfEnvironmentVariable(named = "RUN_RAG_SPLITTER_TESTS", matches = "true")
class PythonTextChunkSplitterTest {
    @TempDir Path dir;

    // Only a protocol peer: it needs Python but no third-party dependencies.
    private PythonTextChunkSplitter create() throws IOException {
        Path script = Files.writeString(dir.resolve("协议 stub.py"), """
                import json, os, sys, time
                from pathlib import Path
                with Path(__file__).with_suffix('.pids').open('a') as f:
                    print(os.getpid(), file=f)
                seen = set()
                for line in sys.stdin:
                    q = json.loads(line)
                    key = q['id']
                    assert key not in seen and q['capacity'] == 768 and q['overlap'] == 0
                    seen.add(key)
                    op = q['text']
                    if op == 'pause':
                        Path(__file__).with_suffix('.ready').touch()
                        while not Path(__file__).with_suffix('.resume').exists():
                            time.sleep(0.01)
                    if op == 'timeout': time.sleep(30)
                    if op == 'eof': sys.exit(1)
                    if op == 'invalid':
                        print('not-json', flush=True)
                        continue
                    if op == 'error':
                        print(json.dumps(dict(id=key, error='INVALID_ARGUMENT')), flush=True)
                        continue
                    if op == 'stderr': print('x' * 200000, file=sys.stderr, flush=True)
                    if op == 'wrong': key = 'wrong-' + str(key)
                    assert op in ['wrong', 'stderr', 'pause', '甲😀乙\\n\\n尾段']
                    print(json.dumps(dict(id=key, spans=[dict(start=0, end=len(op.encode('utf-16-le'))//2)])), flush=True)
                """);
        String python = System.getenv().getOrDefault("RAG_SPLITTER_PYTHON", "python");
        return new PythonTextChunkSplitter(new JsonMapper(), python, script.toString(), Duration.ofSeconds(5));
    }

    private void checkSuccess(TextChunkSplitter worker) {
        assertEquals(List.of(new TextSpan(0, 8)), worker.split("甲😀乙\n\n尾段", 768, 0));
    }

    @Test
    void reusesProcessDrainsStderrAndClosesIt() throws Exception {
        var worker = create();
        try (worker) {
            checkSuccess(worker);
            assertEquals(List.of(new TextSpan(0, 6)), worker.split("stderr", 768, 0));
            checkSuccess(worker);
        }
        worker.close();
        var pids = Files.readAllLines(dir.resolve("协议 stub.pids"));
        assertEquals(1, pids.size());
        var handle = ProcessHandle.of(Long.parseLong(pids.getFirst()));
        if (handle.isPresent()) handle.get().onExit().get(2, java.util.concurrent.TimeUnit.SECONDS);
    }

    @Test
    void closeWaitsForInFlightRequestAndRejectsLaterCalls() throws Exception {
        try (var worker = create(); var pool = Executors.newFixedThreadPool(2)) {
            var request = pool.submit(() -> worker.split("pause", 768, 0));
            while (!Files.exists(dir.resolve("协议 stub.ready"))) {
                if (request.isDone()) fail("Worker exited before pausing: " + request.get());
                Thread.sleep(10);
            }
            var closing = new CountDownLatch(1);
            var close = pool.submit(() -> {
                closing.countDown();
                worker.close();
            });
            try {
                assertTrue(closing.await(1, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> close.get(100, TimeUnit.MILLISECONDS));
            } finally {
                Files.createFile(dir.resolve("协议 stub.resume"));
            }
            assertEquals(List.of(new TextSpan(0, 5)), request.get(2, TimeUnit.SECONDS));
            close.get(2, TimeUnit.SECONDS);
            assertThrows(IllegalStateException.class, () -> worker.split("later", 768, 0));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"eof", "invalid", "wrong", "error", "timeout"})
    void rejectsBrokenReplyAndRecoversOnNextCall(String operation) throws Exception {
        try (var worker = create()) {
            assertThrows(RuntimeException.class, () -> worker.split(operation, 768, 0));
            checkSuccess(worker);
        }
        if (List.of("timeout", "eof").contains(operation)) {
            assertEquals(2, Files.readAllLines(dir.resolve("协议 stub.pids")).size());
        }
    }
}
