CREATE TABLE rag_summary_cache
(
    book_file_id BIGINT NOT NULL,
    request_hash BINARY(32) NOT NULL,
    summary_text MEDIUMTEXT NOT NULL,
    PRIMARY KEY (book_file_id, request_hash),
    CONSTRAINT fk_rag_summary_state FOREIGN KEY (book_file_id)
        REFERENCES rag_index_state (book_file_id) ON DELETE CASCADE
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
