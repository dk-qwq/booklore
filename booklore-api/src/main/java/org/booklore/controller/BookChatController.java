package org.booklore.controller;


import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import lombok.RequiredArgsConstructor;
import org.booklore.config.security.annotation.CheckLibraryAccess;
import org.booklore.model.dto.ChatResponse;
import org.booklore.model.dto.SourceResponse;
import org.booklore.model.dto.request.ChatRequest;
import org.booklore.service.rag.BookChatService;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

@RestController
@RequestMapping("/api/v1/libraries/{libraryId}/chat")
@RequiredArgsConstructor
@Tag(name = "Library chat", description = "Ask questions about books in one library")
public class BookChatController {
    private final BookChatService bookChatService;

    @Operation(summary = "Ask a question in a library")
    @PostMapping
    @CheckLibraryAccess(libraryIdParam = "libraryId")
    public ResponseEntity<ChatResponse> ask(
            @PathVariable long libraryId,
            @Validated @RequestBody ChatRequest request) {
        return ResponseEntity.ok(bookChatService.ask(libraryId, request));
    }

    @Operation(summary = "Resolve a citation to a reader locator")
    @GetMapping("/sources/{chunkId}")
    @CheckLibraryAccess(libraryIdParam = "libraryId")
    public ResponseEntity<SourceResponse> getSource(
            @PathVariable long libraryId,
            @PathVariable UUID chunkId) {
        return ResponseEntity.ok(bookChatService.getSource(libraryId, chunkId));
    }
}
