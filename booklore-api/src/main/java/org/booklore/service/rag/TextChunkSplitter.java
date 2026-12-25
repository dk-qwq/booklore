package org.booklore.service.rag;

import java.util.List;

public interface TextChunkSplitter {
    List<TextSpan> split(String text, int capacity, int overlap);
}
