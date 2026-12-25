package org.booklore.service.rag;

import jakarta.annotation.PreDestroy;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.booklore.config.RagProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.PropertyNamingStrategies;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.regex.Pattern;

@Service
public class QdrantChunkStore implements AutoCloseable {
    private final int DIMENSIONS;
    private static final String DISTANCE = "Cosine";
    private static final int PAGE_SIZE = 128;
    private final String collection;
    private static final Pattern WHITESPACE = Pattern.compile("[\\s\\p{Z}\\u200B]+");

    private final RestClient restClient;
    private final CloseableHttpClient client;
    private final ObjectMapper mapper;
    private boolean initialized;

    public QdrantChunkStore(ObjectMapper objectMapper,
                            RagProperties ragProperties,
                            @Value("${QDRANT_URL:http://localhost:6333}") String baseUrl,
                            @Value("${QDRANT_API_KEY:}") String apiKey) {

        DIMENSIONS = ragProperties.embedding().dimensions();
        collection = ragProperties.qdrant().collection();

        // Apache classic uses HTTP/1.1. Expire pooled connections before the server's ~5s idle limit.
        var pool = PoolingHttpClientConnectionManagerBuilder.create()
                .setMaxConnTotal(10)
                .setMaxConnPerRoute(5)
                .setDefaultConnectionConfig(ConnectionConfig.custom()
                        .setConnectTimeout(Timeout.ofSeconds(5))
                        .setValidateAfterInactivity(TimeValue.ofSeconds(1))
                        .build())
                .build();
        client = HttpClients.custom()
                .setConnectionManager(pool)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectionRequestTimeout(Timeout.ofSeconds(5))
                        .setResponseTimeout(Timeout.ofSeconds(30))
                        .build())
                .setKeepAliveStrategy((response, context) -> TimeValue.ofSeconds(2))
                .disableAutomaticRetries()
                .disableRedirectHandling()
                .build();
        var factory = new HttpComponentsClientHttpRequestFactory(client);
        var builder = RestClient.builder().baseUrl(baseUrl + "/collections/" + collection)
                .requestFactory(factory);
        if (!apiKey.isBlank()) {
            builder.defaultHeader("api-key", apiKey);
        }
        this.restClient = builder.build();
        // Apply Qdrant's naming convention to nested locators without changing BookLore's JSON.
        this.mapper = objectMapper.rebuild().propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();
    }

    @Override
    @PreDestroy
    public void close() throws IOException {
        client.close();
    }

    private JsonNode call(HttpMethod method, String path, Object body) {
        // Reads and deterministic point/index upserts are replayable. Never replay collection
        // creation or filter deletes after an ambiguous response.
        byte[] bytes = body == null ? null : mapper.writeValueAsBytes(body);
        boolean replayable = switch (path) {
            case "/points/query", "/points/count", "/points/scroll" -> method == HttpMethod.POST;
            case "/points?wait=true", "/index?wait=true" -> method == HttpMethod.PUT;
            default -> method == HttpMethod.GET;
        };
        if (!replayable) {
            return send(method, path, bytes);
        }
        return RagHttpRetry.execute("Qdrant " + method + " " + path, () -> send(method, path, bytes));
    }

    private JsonNode send(HttpMethod method, String path, byte[] body) {
        var request = restClient.method(method).uri(path).accept(MediaType.APPLICATION_JSON);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        JsonNode response = request.retrieve().body(JsonNode.class);
        if (response == null || !"ok".equals(response.path("status").asString(""))
                || response.path("result").isNull() || !response.has("result")) {
            throw new IllegalStateException("Qdrant " + method + " " + path + " failed: "
                    + (response == null ? "empty response" : response.path("status")));
        }
        return response.get("result");
    }

    private void write(HttpMethod method, String path, Object body) {
        JsonNode result = call(method, path + "?wait=true", body);
        if (!"completed".equals(result.path("status").asString(""))) {
            throw new IllegalStateException("Qdrant " + path + " incomplete: " + result);
        }
    }

    public synchronized void ensureCollection() {
        if (call(HttpMethod.GET, "/exists", null).required("exists").booleanValue()) {
            JsonNode vectors = call(HttpMethod.GET, "", null).at("/config/params/vectors");
            // Qdrant can expose the default vector under the empty name.
            if (vectors.size() == 1 && vectors.has("")) {
                vectors = vectors.get("");
            }
            if (vectors.path("size").asInt(-1) != DIMENSIONS
                    || !DISTANCE.equalsIgnoreCase(vectors.path("distance").asString(""))) {
                throw new IllegalStateException("Expected Qdrant vectors " + DIMENSIONS + " " + DISTANCE
                        + ", got " + vectors);
            }
        } else {
            var config = Map.of("vectors", Map.of("size", DIMENSIONS, "distance", DISTANCE));
            if (!call(HttpMethod.PUT, "", config).booleanValue()) {
                throw new IllegalStateException("Qdrant collection creation failed");
            }
        }
        createIndex("library_id", "integer");
        createIndex("book_file_id", "integer");
        createIndex("revision", "keyword");
        initialized = true;
    }

    private void createIndex(String field, String schema) {
        write(HttpMethod.PUT, "/index", Map.of("field_name", field, "field_schema", schema));
    }

    private synchronized void initializeIfNeeded() {
        if (!initialized) {
            ensureCollection();
        }
    }

    public UUID chunkId(long bookFileId, String revision, int chunkIndex) {
        String name = bookFileId + ":" + revision + ":" + chunkIndex;
        return UUID.nameUUIDFromBytes(name.getBytes(StandardCharsets.UTF_8));
    }

    private record Payload(long libraryId, long bookId, long bookFileId, String fileHash,
                           String revision, int chunkIndex, String text, EpubLocator sourceLocator, int level) {
    }

    private record Point(UUID id, Payload payload, List<Float> vector) {
    }

    private void validateVector(List<Float> vector) {
        if (vector == null || vector.size() != DIMENSIONS
                || vector.stream().anyMatch(value -> value == null || !Float.isFinite(value))) {
            throw new IllegalArgumentException("Expected " + DIMENSIONS + " finite vector components");
        }
    }

    public void upsertChunks(IndexSource source, List<EpubChunk> chunks, List<List<Float>> vectors) {
        if (chunks.size() != vectors.size()) {
            throw new IllegalArgumentException("Chunk and vector counts must match");
        }
        if (chunks.isEmpty()) {
            return;
        }
        List<Point> points = new ArrayList<>(chunks.size());
        for (int i = 0; i < chunks.size(); i++) {
            validateVector(vectors.get(i));
            EpubChunk chunk = chunks.get(i);
            UUID id = chunkId(source.bookFileId(), source.revision(), chunk.chunkIndex());
            var payload = new Payload(source.libraryId(), source.bookId(), source.bookFileId(),
                    source.fileHash(), source.revision(), chunk.chunkIndex(), chunk.text(), chunk.locator(), chunk.level());
            points.add(new Point(id, payload, vectors.get(i)));
        }
        initializeIfNeeded();
        // A dropped response can follow a successful write. Reuse the same point IDs and vectors.
        write(HttpMethod.PUT, "/points", Map.of("points", points));
    }

    private static Map<String, Object> match(String key, Object value) {
        return Map.of("key", key, "match", Map.of("value", value));
    }

    private static Map<String, Object> revisionFilter(long bookFileId, String revision) {
        return Map.of("must", List.of(match("book_file_id", bookFileId), match("revision", revision)));
    }

    private StoredChunk readChunk(JsonNode point, long libraryId) {
        UUID id = UUID.fromString(point.required("id").asString());
        Payload payload = mapper.treeToValue(point.required("payload"), Payload.class);
        if (payload.libraryId() != libraryId) {
            throw new IllegalStateException("Qdrant returned a chunk outside the requested library");
        }
        return new StoredChunk(id, payload.chunkIndex(), payload.text(), payload.sourceLocator(),
                payload.libraryId(), payload.bookId(), payload.bookFileId(), payload.fileHash(), payload.revision(), payload.level());
    }

    public List<SearchHit> search(long libraryId, List<Float> vector, int limit) {
        validateVector(vector);
        if (limit <= 0) {
            return List.of();
        }
        var body = Map.of("query", vector, "limit", limit, "with_payload", true, "with_vector", false,
                "filter", Map.of("must", List.of(match("library_id", libraryId))));
        JsonNode result = call(HttpMethod.POST, "/points/query", body);
        List<SearchHit> hits = new ArrayList<>();
        for (JsonNode point : result.required("points")) {
            hits.add(new SearchHit(readChunk(point, libraryId), point.required("score").doubleValue()));
        }
        return hits;
    }

    // Stop immediately when the visitor has collected enough matches.
    private void scroll(List<Map<String, Object>> conditions, Object payload, int pageSize,
                        Predicate<JsonNode> continueAfter) {
        scroll(conditions, payload, pageSize, false, continueAfter);
    }

    private void scroll(List<Map<String, Object>> conditions, Object payload, int pageSize,
                        boolean vectors, Predicate<JsonNode> continueAfter) {
        var body = mapper.createObjectNode();
        body.set("filter", mapper.valueToTree(Map.of("must", conditions)));
        body.set("with_payload", mapper.valueToTree(payload));
        body.put("with_vector", vectors);
        body.put("limit", pageSize);
        while (true) {
            JsonNode result = call(HttpMethod.POST, "/points/scroll", body);
            for (JsonNode point : result.required("points")) {
                if (!continueAfter.test(point)) {
                    return;
                }
            }
            JsonNode offset = result.get("next_page_offset");
            if (offset == null || offset.isNull()) {
                return;
            }
            body.set("offset", offset);
        }
    }

    Set<Integer> reusableChunks(IndexSource source, List<EpubChunk> chunks) {
        var reusable = new LinkedHashSet<Integer>();
        scroll(List.of(match("book_file_id", source.bookFileId()), match("revision", source.revision())),
                true, PAGE_SIZE, true, point -> {
            var payload = point.path("payload");
            int index = payload.path("chunk_index").asInt(-1);
            if (index < 0 || index >= chunks.size()) return true;
            var chunk = chunks.get(index);
            if (chunk.chunkIndex() != index
                    || !chunkId(source.bookFileId(), source.revision(), index).toString().equals(point.path("id").asString(""))
                    || !validVector(point.path("vector"))) return true;
            var expected = new Payload(source.libraryId(), source.bookId(), source.bookFileId(),
                    source.fileHash(), source.revision(), index, chunk.text(), chunk.locator(), chunk.level());
            if (!payload.path("level").isIntegralNumber() || !payload.path("chunk_index").isIntegralNumber()) return true;
            try {
                if (expected.equals(mapper.treeToValue(payload, Payload.class))) reusable.add(index);
            } catch (tools.jackson.core.JacksonException invalidPayload) {
                // A malformed payload is replaced by the next upsert.
            }
            return true;
        });
        return reusable;
    }

    private boolean validVector(JsonNode vector) {
        if (!vector.isArray() || vector.size() != DIMENSIONS) return false;
        boolean nonzero = false;
        for (var component : vector) {
            if (!component.isNumber() || !Float.isFinite(component.floatValue())) return false;
            nonzero |= component.floatValue() != 0;
        }
        return nonzero;
    }

    private static String normalize(String text) {
        return WHITESPACE.matcher(text).replaceAll(" ").trim();
    }

    public List<StoredChunk> findQuote(long libraryId, String quote, int limit) {
        String needle = normalize(quote);
        if (needle.isEmpty() || limit <= 0) {
            return List.of();
        }
        List<StoredChunk> matches = new ArrayList<>();
        scroll(List.of(match("library_id", libraryId)), true, PAGE_SIZE, point -> {
            StoredChunk chunk = readChunk(point, libraryId);
            if (normalize(chunk.text()).contains(needle)) {
                matches.add(chunk);
            }
            return matches.size() < limit;
        });
        return matches;
    }

    public Optional<StoredChunk> findChunk(long libraryId, UUID chunkId) {
        var conditions = List.of(match("library_id", libraryId), Map.<String, Object>of("has_id", List.of(chunkId)));
        List<StoredChunk> matches = new ArrayList<>(1);
        scroll(conditions, true, 1, point -> {
            matches.add(readChunk(point, libraryId));
            return false;
        });
        return matches.stream().findFirst();
    }

    public long countChunks(long bookFileId, String revision) {
        var body = Map.of("filter", revisionFilter(bookFileId, revision), "exact", true);
        return call(HttpMethod.POST, "/points/count", body).required("count").longValue();
    }

    public Set<String> listRevisions(long bookFileId) {
        Set<String> revisions = new LinkedHashSet<>();
        scroll(List.of(match("book_file_id", bookFileId)), List.of("revision"), PAGE_SIZE, point -> {
            revisions.add(point.required("payload").required("revision").asString());
            return true;
        });
        return revisions;
    }

    public void deleteRevision(long bookFileId, String revision) {
        write(HttpMethod.POST, "/points/delete", Map.of("filter", revisionFilter(bookFileId, revision)));
    }

    public void deleteBookFile(long bookFileId) {
        var filter = Map.of("must", List.of(match("book_file_id", bookFileId)));
        write(HttpMethod.POST, "/points/delete", Map.of("filter", filter));
    }
}
