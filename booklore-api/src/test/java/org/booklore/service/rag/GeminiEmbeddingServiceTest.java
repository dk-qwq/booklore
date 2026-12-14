package org.booklore.service.rag;

import com.google.genai.Models;
import com.google.genai.types.ContentEmbedding;
import com.google.genai.types.EmbedContentConfig;
import com.google.genai.types.EmbedContentResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;

import java.util.Collections;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mockConstruction;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class GeminiEmbeddingServiceTest {
    private MockedConstruction<Models> models;
    private GeminiEmbeddingService service;

    @BeforeEach
    void setUp() {
        models = mockConstruction(Models.class);
        service = new GeminiEmbeddingService("test-key");
    }

    @AfterEach
    void tearDown() {
        models.close();
        service.close();
    }

    private static EmbedContentResponse embedding(List<Float> values) {
        return EmbedContentResponse.builder().embeddings(ContentEmbedding.builder().values(values)).build();
    }

    @Test
    void distinguishesDocumentAndQueryInputsAndRequestsQdrantDimensions() {
        var api = models.constructed().getFirst();
        var vector = Collections.nCopies(768, 0.25f);
        when(api.embedContent(anyString(), anyString(), any(EmbedContentConfig.class))).thenReturn(embedding(vector));

        assertThat(service.embedDocument("Alice", "Rabbit")).isEqualTo(vector);
        assertThat(service.embedQuery("watch")).isEqualTo(vector);

        verify(api).embedContent(eq("gemini-embedding-2"), eq("title: Alice | text: Rabbit"),
                argThat(config -> config.outputDimensionality().orElse(0) == 768));
        verify(api).embedContent(eq("gemini-embedding-2"), eq("task: search result | query: watch"),
                argThat(config -> config.outputDimensionality().orElse(0) == 768));
    }

    @Test
    void rejectsMissingAndWrongSizedEmbeddings() {
        when(models.constructed().getFirst().embedContent(anyString(), anyString(), any(EmbedContentConfig.class)))
                .thenReturn(EmbedContentResponse.builder().build(), embedding(List.of(1f)));

        assertThatThrownBy(() -> service.embedQuery("watch"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("no embedding");
        assertThatThrownBy(() -> service.embedDocument(null, "Rabbit"))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("768");
    }
}
