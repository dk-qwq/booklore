package org.booklore.service.rag;

import lombok.extern.slf4j.Slf4j;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.PropertyNamingStrategies;

import java.net.http.HttpClient;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import org.springframework.jdbc.core.JdbcTemplate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

@Slf4j
@Component
public class DeepSeekSummaryModel implements SummaryModel {

    private final static String SUMMARY_PROMPT = """
            你是一个专业的信息摘要引擎，负责将多条零散输入整合为一段准确、连贯、可读的摘要。

            【任务】
            用户会提供一组字符串输入（可能来自日志、评论、文档片段、对话记录等）。你需要理解这些输入的整体含义，产出一段摘要。

            【输出要求】
            1. 只输出摘要正文，不要输出任何解释、标题、Markdown 标记或"以下是摘要"之类的引导语。
            2. 摘要长度控制在 3～6 句话（约 100～200 字），除非输入内容极少或极多，可适当伸缩。
            3. 使用与输入内容一致的语言（中文输入用中文，英文输入用英文；混合时以主要语言为准）。
            4. 摘要必须忠实于输入，不得编造输入中不存在的事实、数字或结论。
            5. 若输入之间存在矛盾，如实指出分歧，不要擅自裁决。
            6. 若输入为空或全部为无意义内容，输出"无有效内容可摘要"。
            7. 合并重复信息，保留关键细节（人名、时间、数值、结论性判断），剔除语气词和噪声。

            【风格】
            客观、简洁、信息密度高。用陈述句，避免主观评价和修饰性辞藻。""";

    private final static int MAX_ANSWER_TOKEN = 2048;

    private final RestClient restClient;
    private final ObjectMapper mapper;
    private final String model;
    private final boolean hasApiKey;
    private final JdbcTemplate jdbc;
    private final String endpoint;

    public DeepSeekSummaryModel(ObjectMapper objectMapper, JdbcTemplate jdbc,
                                @Value("${DEEPSEEK_API_KEY:}") String apiKey,
                                @Value("${DEEPSEEK_MODEL:deepseek-flash}") String model,
                                @Value("${DEEPSEEK_BASE_URL:https://api.deepseek.com/chat/completions}") String baseUrl) {

        var client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();
        var factory = new JdkClientHttpRequestFactory(client);
        factory.setReadTimeout(Duration.ofSeconds(30));
        var builder = RestClient.builder().baseUrl(baseUrl).requestFactory(factory);
        hasApiKey = !apiKey.isBlank();
        if (hasApiKey) {
            builder.defaultHeader("Authorization", "Bearer " + apiKey);
        }
        builder.defaultHeader("Content-Type", "application/json");

        this.restClient = builder.build();
        this.mapper = objectMapper.rebuild().propertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE).build();
        this.model = model;
        this.jdbc = jdbc;
        this.endpoint = baseUrl;
    }

    private JsonNode call(HttpMethod httpMethod, String url, JsonNode body) {
        if (!hasApiKey) {
            throw new IllegalStateException("DeepSeek service requires DEEPSEEK_API_KEY");
        }

        var request = restClient.method(httpMethod).uri(url).accept(MediaType.APPLICATION_JSON);
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).body(body);
        }
        return request.retrieve().body(JsonNode.class);
    }

    private record Message(String role, String content) {
    }

    @Override
    public String summarize(List<String> inputs) {
        return summarize(0, inputs);
    }

    private JsonNode request(List<String> inputs) {
        var body = mapper.createObjectNode();
        body.put("stream", false);
        body.put("max_tokens", MAX_ANSWER_TOKEN);
        body.put("model", model);
        body.putObject("thinking").put("type", "disabled");

        List<Message> messages = new ArrayList<>();
        messages.add(new Message("system", SUMMARY_PROMPT));
        messages.add(new Message("user", mapper.writeValueAsString(inputs)));

        body.set("messages", mapper.valueToTree(messages));

        return body;
    }

    @Override
    public String recipe() {
        // Never include authorization headers or return the raw endpoint.
        return java.util.HexFormat.of().formatHex(requestKey(request(List.of())));
    }

    private byte[] requestKey(JsonNode body) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(mapper.writeValueAsBytes(List.of(endpoint, body)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    @Override
    public String summarize(long bookFileId, List<String> inputs) {
        var body = request(inputs);
        if (bookFileId == 0) return generate(bookFileId, body);
        byte[] key = requestKey(body);
        var cached = jdbc.queryForList(
                "SELECT summary_text FROM rag_summary_cache WHERE book_file_id = ? AND request_hash = ?",
                String.class, bookFileId, key);
        if (!cached.isEmpty() && !cached.getFirst().isBlank()) return cached.getFirst();

        // Each summary worker commits independently, before reporting its group complete.
        var summary = generate(bookFileId, body);
        jdbc.update("""
                INSERT INTO rag_summary_cache (book_file_id, request_hash, summary_text) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE summary_text = VALUES(summary_text)
                """, bookFileId, key, summary);
        return summary;
    }

    private static final int MAX_ATTEMPTS = 4;

    private String generate(long bookFileId, JsonNode body) {
        var group = BookSummaryService.CURRENT_GROUP.isBound() ? BookSummaryService.CURRENT_GROUP.get() : null;
        String context = "DeepSeek summary file=" + bookFileId + (group == null ? ""
                : " level=" + group.level() + " group=" + group.number());
        for (int attempt = 1; ; attempt++) {
            String failure;
            boolean retryable;
            try {
                var response = call(HttpMethod.POST, "", body);
                if (response == null) {
                    failure = "empty response body";
                    retryable = true;
                } else {
                    var choice = response.path("choices").path(0);
                    var content = choice.path("message").path("content");
                    String reason = choice.path("finish_reason").asString("missing");
                    boolean empty = !content.isString() || content.asString().isBlank();
                    if (!empty && ("stop".equals(reason) || choice.path("finish_reason").isMissingNode())) {
                        return content.asString();
                    }
                    var usage = response.path("usage");
                    failure = "finish_reason=" + reason + " content_chars="
                            + (content.isString() ? content.asString().length() : 0)
                            + " prompt_tokens=" + usage.path("prompt_tokens").asInt(-1)
                            + " completion_tokens=" + usage.path("completion_tokens").asInt(-1)
                            + " total_tokens=" + usage.path("total_tokens").asInt(-1)
                            + " max_tokens=" + MAX_ANSWER_TOKEN;
                    retryable = switch (reason) {
                        case "stop", "missing", "length", "insufficient_system_resource" -> true;
                        default -> false;
                    };
                }
            } catch (RestClientException ex) {
                // HTTP exceptions may contain the response body. Keep it out of logs and failure_reason.
                int status = ex instanceof RestClientResponseException http ? http.getStatusCode().value() : 0;
                failure = ex.getClass().getSimpleName() + (status == 0 ? "" : " HTTP " + status)
                        + (ex.getCause() == null ? "" : " cause=" + ex.getCause().getClass().getSimpleName());
                retryable = status == 408 || status == 429 || status == 500 || RagHttpRetry.isTransient(ex);
            }

            String message = context + " attempt=" + attempt + "/" + MAX_ATTEMPTS + " " + failure;
            if (!retryable || attempt == MAX_ATTEMPTS || Thread.currentThread().isInterrupted()) {
                log.error("{}; no further retries", message);
                throw new IllegalStateException(message);
            }
            long delay = 1000L << (attempt - 1);
            log.warn("{}; retrying in {} ms", message, delay);
            try {
                Thread.sleep(delay);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(message + " retry interrupted", interrupted);
            }
            if (RagHttpRetry.ON_RETRY.isBound()) RagHttpRetry.ON_RETRY.get().run();
        }
    }
}
