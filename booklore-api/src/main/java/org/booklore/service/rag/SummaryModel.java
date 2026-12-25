package org.booklore.service.rag;

import java.util.List;

public interface SummaryModel {
    String summarize(List<String> inputs);

    default String summarize(long bookFileId, List<String> inputs) {
        return summarize(inputs);
    }
}
