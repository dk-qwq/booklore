package org.booklore.service.rag;

import java.util.List;

public record ModelAnswer(
        String answer, List<Integer> sourceIds, boolean insufficientEvidence
) {
}
