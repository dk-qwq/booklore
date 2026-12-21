package org.booklore.model.entity;

import jakarta.persistence.*;
import lombok.*;
import org.booklore.model.enums.RagIndexStatus;

import java.time.Instant;

@Entity
@Getter @Setter @Builder @NoArgsConstructor @AllArgsConstructor
@Table(name = "rag_index_state")
public class RagIndexStateEntity {
    @Id @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(name = "book_file_id", nullable = false, unique = true)
    private Long bookFileId;

    @Column(name = "book_id", nullable = false)
    private Long bookId;

    @Column(name = "library_id", nullable = false)
    private Long libraryId;

    @Column(name = "active_file_hash", length = 64)
    private String activeFileHash;

    @Column(name = "active_revision", length = 64)
    private String activeRevision;

    @Column(name = "pending_revision", length = 64)
    private String pendingRevision;

    @Column(name = "chunk_count", nullable = false)
    private int chunkCount;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 64)
    private RagIndexStatus status;

    @Column(name = "failure_reason", length = 500)
    private String failureReason;

    @Column(name = "indexed_at")
    private Instant indexedAt;

    @Column(name = "updated_at", nullable = false)
    private Instant updatedAt;
}
