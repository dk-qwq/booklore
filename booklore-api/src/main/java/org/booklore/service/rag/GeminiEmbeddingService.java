package org.booklore.service.rag;

import com.google.genai.Client;
import com.google.genai.types.ContentEmbedding;
import com.google.genai.types.EmbedContentConfig;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
@Lazy
public class GeminiEmbeddingService {
    private static final String MODEL = "gemini-embedding-2";
    private static final int DIMENSIONS = 768;
    private static final EmbedContentConfig CONFIG =
            EmbedContentConfig.builder().outputDimensionality(DIMENSIONS).build();

    private final Client client;

    public GeminiEmbeddingService(@Value("${GOOGLE_API_KEY}") String googleApiKey) {
        client = Client.builder().apiKey(googleApiKey).build();
    }

    public List<Float> embedDocument(String bookTitle, String chunkText) {
        String title = (bookTitle == null || bookTitle.isEmpty()) ? "none" : bookTitle;
        return embed("title: " + title + " | text: " + chunkText);
    }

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
