package org.booklore.model.dto;

import java.util.List;

public record ChatResponse(
        String answer,
        boolean insufficientEvidence,
        List<Citation> citations,
        String rewrittenQuery) {
}
