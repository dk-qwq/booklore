package org.booklore.service.rag;

import com.google.genai.Client;
import com.google.genai.types.ContentEmbedding;
import com.google.genai.types.EmbedContentConfig;
import jakarta.annotation.PreDestroy;
import org.booklore.config.RagProperties;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@Lazy
@ConditionalOnProperty(
        prefix = "rag.embedding",
        name = "provider",
        havingValue = "gemini"
)
public class GeminiEmbeddingService implements EmbeddingService {
    private final String MODEL;
    private final int DIMENSIONS;
    private final EmbedContentConfig CONFIG;
    private final Client client;

    public GeminiEmbeddingService(
            RagProperties ragProperties,
            @Value("${GOOGLE_API_KEY}") String googleApiKey) {

        MODEL = ragProperties.embedding().model();
        DIMENSIONS = ragProperties.embedding().dimensions();
        CONFIG = EmbedContentConfig.builder()
                .outputDimensionality(DIMENSIONS).build();

        client = Client.builder().apiKey(googleApiKey).build();
    }

    private List<Float> embedDocument(String bookTitle, String chunkText) {
        String title = (bookTitle == null || bookTitle.isEmpty()) ? "none" : bookTitle;
        return embed("title: " + title + " | text: " + chunkText);
    }

    @Override
    public List<List<Float>> embedDocuments(String bookTitle, List<String> texts) {
        return texts.stream()
                .map(t -> embedDocument(bookTitle, t))
                .toList();
    }

    @Override
    public List<Float> embedQuery(String query) {
        return embed("task: search result | query: " + query);
    }

    private List<Float> embed(String input) {
        var response = client.models.embedContent(MODEL, input, CONFIG);
        var vector = response.embeddings()
                .flatMap(embeddings -> embeddings.stream().findFirst())
                .flatMap(ContentEmbedding::values)
                .orElseThrow(() -> new IllegalStateException("Gemini returned no embedding"));

        if (vector.size() != DIMENSIONS) {
            throw new IllegalStateException("Expected " + DIMENSIONS + " Gemini vector components, got " + vector.size());
        }

        return vector;
    }

    @PreDestroy
    public void close() {
        client.close();
    }
}
