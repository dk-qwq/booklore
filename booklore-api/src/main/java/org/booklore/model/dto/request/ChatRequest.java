package org.booklore.model.dto.request;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

import java.util.List;
import java.util.UUID;

@Data
public class ChatRequest {
    @NotBlank(message = "Question is required")
    @Size(max = 2000, message = "Question is too long")
    private String question;

    @Size(max = 10, message = "At most 10 history turns")
    @NotNull
    private List<@NotNull @Valid ChatTurn> history = List.of();

    @Size(max = 10, message = "at most 10 source ids")
    @NotNull
    private List<@NotNull UUID> sourceIds = List.of();
}
