package org.booklore.service.rag;

import jakarta.annotation.PreDestroy;
import org.booklore.config.RagProperties;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;

@Component
public class PythonTextChunkSplitter implements TextChunkSplitter, AutoCloseable {
    private final ObjectMapper mapper;
    private final String python;
    private final String script;
    private final Duration timeout;

    private Process worker;
    private BufferedWriter stdin;
    private BufferedReader stdout;

    private boolean closed;

    private final ExecutorService executor =
            Executors.newCachedThreadPool(r -> {
                Thread thread = new Thread(r, "python-splitter-thread");
                thread.setDaemon(true);
                return thread;
            });

    @Autowired
    public PythonTextChunkSplitter(
            ObjectMapper mapper,
            RagProperties ragProperties
    ) {
        this(
                mapper,
                ragProperties.splitter().python(),
                ragProperties.splitter().script(),
                ragProperties.splitter().timeout()
        );
    }


    public PythonTextChunkSplitter(
            ObjectMapper mapper, String python, String script, Duration timeout
    ) {

        this.mapper = mapper;
        this.python = python;
        this.script = script;
        this.timeout = timeout;

        if (timeout.isNegative() || timeout.isZero()) {
            throw new IllegalArgumentException("Invalid timeout");
        }
    }

    private Process startWorker() {
        try {
            Process process = new ProcessBuilder(
                    python, "-u", "-X", "utf8", script
            ).redirectError(ProcessBuilder.Redirect.INHERIT).start();

            stdin = new BufferedWriter(
                    new OutputStreamWriter(
                            process.getOutputStream(), StandardCharsets.UTF_8
                    )
            );
            stdout = new BufferedReader(
                    new InputStreamReader(
                            process.getInputStream(), StandardCharsets.UTF_8
                    )
            );
            return process;
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to start Python worker", e);
        }
    }

    private record SplitRequest(String id, String text, int capacity, int overlap) {
    }

    private record SplitResponse(String id, List<TextSpan> spans, String error) {
    }

    private List<TextSpan> split(String id, String text, int capacity, int overlap) {
        if (worker == null || !worker.isAlive()) {
            stopWorker();
            worker = startWorker();
        }

        final BufferedWriter writer = stdin;
        final BufferedReader reader = stdout;

        Future<SplitResponse> future = executor.submit(() -> {
            String request = mapper.writeValueAsString(
                    new SplitRequest(id, text, capacity, overlap)
            );
            writer.write(request);
            writer.newLine();
            writer.flush();

            String line = reader.readLine();
            if (line == null) {
                throw new EOFException("Python worker exited");
            }

            return mapper.readValue(line, SplitResponse.class);
        });

        SplitResponse response;
        try {
            response = future.get(
                    timeout.toNanos(), TimeUnit.NANOSECONDS
            );

            if (response == null || !id.equals(response.id())) {
                throw new IllegalStateException("Invalid response ID");
            }
        } catch (InterruptedException e) {
            future.cancel(true);
            stopWorker();
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Python split interrupted", e);
        } catch (Exception e) {
            future.cancel(true);
            stopWorker();
            throw new IllegalStateException("Python split failed", e);
        }

        if (response.error != null) {
            throw new IllegalStateException(response.error);
        }
        if (response.spans == null) {
            throw new IllegalStateException("Missing spans");
        }

        return response.spans;
    }


    @Override
    public synchronized List<TextSpan> split(String text, int capacity, int overlap) {
        if (closed) {
            throw new IllegalStateException("Splitter is closed");
        }

        String id = UUID.randomUUID().toString();

        return split(id, text, capacity, overlap);
    }

    private void stopWorker() {
        Process process = worker;

        worker = null;
        stdin = null;
        stdout = null;

        if (process != null) {
            process.destroyForcibly();
        }
    }

    @PreDestroy
    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }

        closed = true;
        stopWorker();
        executor.shutdownNow();
    }
}
