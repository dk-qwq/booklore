package org.booklore.service.rag;

import java.util.List;

public interface EmbeddingService {
    List<List<Float>> embedDocuments(String bookTitle, List<String> texts);

    List<Float> embedQuery(String query);
}
