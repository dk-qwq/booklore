package org.booklore.service.rag;

import org.booklore.config.RagProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import tools.jackson.databind.json.JsonMapper;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RagProperties.class)
@Import({JsonMapper.class, PythonTextChunkSplitter.class, EpubChunkExtractor.class})
class SplitterTestConfig {}
