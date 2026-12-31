package org.booklore.service.rag;

import java.util.List;

public interface SummaryModel {
    String summarize(List<String> inputs);

    // Other implementations must override this when their output recipe changes.
    default String recipe() { return "local-v1"; }

    default String summarize(long bookFileId, List<String> inputs) {
        return summarize(inputs);
    }
}
