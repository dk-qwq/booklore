CREATE TABLE rag_index_state
(
    id               BIGINT      NOT NULL AUTO_INCREMENT,
    book_file_id     BIGINT      NOT NULL,
    book_id          BIGINT      NOT NULL,
    library_id       BIGINT      NOT NULL,

    active_file_hash CHAR(64) NULL,
    active_revision  CHAR(64) NULL,
    pending_revision CHAR(64) NULL,

    chunk_count      INT         NOT NULL DEFAULT 0,
    status           VARCHAR(64) NOT NULL,
    failure_reason   VARCHAR(500) NULL,

    indexed_at       DATETIME(6) NULL,
    updated_at       DATETIME(6) NOT NULL,

    PRIMARY KEY (id),
    UNIQUE KEY uk_rag_index_state_book_file (book_file_id),
    KEY              idx_rag_index_state_status (status),
    KEY              idx_rag_index_state_library (library_id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;