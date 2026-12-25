package org.booklore.service.rag;

import org.booklore.config.RagProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EmbeddingConfigurationTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(RagProperties.class)
    @Import({OllamaEmbeddingService.class, GeminiEmbeddingService.class, PythonTextChunkSplitter.class, EpubChunkExtractor.class})
    static class EmbeddingConfig {}

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withInitializer(new ConfigDataApplicationContextInitializer())
            .withBean(JsonMapper.class, JsonMapper::new)
            .withUserConfiguration(EmbeddingConfig.class);

    @Test
    void defaultProfileUsesOllamaWithoutGoogleCredentials() {
        runner.withPropertyValues("spring.profiles.active=").run(context -> {
            assertThat(context).hasSingleBean(EmbeddingService.class).hasSingleBean(OllamaEmbeddingService.class);
            var props = context.getBean(RagProperties.class);
            assertThat(props.embedding().model()).isEqualTo("qwen3-embedding:0.6b");
            assertThat(props.embedding().dimensions()).isEqualTo(1024);
            assertThat(props.embedding().batchSize()).isEqualTo(4);
            assertThat(props.embedding().concurrency()).isEqualTo(2);
            assertThat(props.embedding().keepAlive()).isEqualTo(Duration.ofMinutes(30));
            assertThat(props.embedding().timeout()).isEqualTo(Duration.ofSeconds(120));
            assertThat(context).hasSingleBean(TextChunkSplitter.class).hasSingleBean(EpubChunkExtractor.class);
            assertThat(context.getBean(TextChunkSplitter.class)).isInstanceOf(PythonTextChunkSplitter.class);
            assertThat(props.chunking()).isEqualTo(new RagProperties.Chunking(768, 0));
            assertThat(props.qdrant().collection()).isEqualTo("book_chunks_qwen3_v1");
        });
    }

    @Test
    void geminiProfileSwitchesModelDimensionsAndCollectionTogether() {
        runner.withPropertyValues("spring.profiles.active=gemini", "GOOGLE_API_KEY=test-key",
                "rag.splitter.python=python", "rag.splitter.script=worker.py", "rag.splitter.timeout=10s").run(context -> {
            assertThat(context).hasSingleBean(EmbeddingService.class).hasSingleBean(GeminiEmbeddingService.class);
            assertThat(context.getBean(RagProperties.class)).isEqualTo(RagTestProperties.gemini("book_chunks_gemini_v2"));
        });
    }

    @Test
    void devProfileUsesOllama() {
        runner.withPropertyValues("spring.profiles.active=dev").run(context ->
                assertThat(context).hasSingleBean(EmbeddingService.class).hasSingleBean(OllamaEmbeddingService.class));
    }

    @Test
    void testProfileHasEmbeddingSettingsEvenWhenDefaultProfileIsInactive() {
        runner.withPropertyValues("spring.profiles.active=test").run(context ->
                assertThat(context).hasSingleBean(EmbeddingService.class).hasSingleBean(OllamaEmbeddingService.class));
    }

    @Test
    void rejectsOverlapOutsideChunkBounds() {
        assertThatThrownBy(() -> new RagProperties.Chunking(512, -1)).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> new RagProperties.Chunking(512, 512)).isInstanceOf(IllegalStateException.class);
    }
}
