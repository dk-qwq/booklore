package org.booklore.repository;

import org.booklore.model.entity.RagIndexStateEntity;
import org.booklore.model.enums.RagIndexStatus;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface RagIndexStateRepository extends JpaRepository<RagIndexStateEntity, Long> {
    Optional<RagIndexStateEntity> findByBookFileId(Long bookFileId);
    List<RagIndexStateEntity> findByBookFileIdIn(Collection<Long> bookFileIds);
    List<RagIndexStateEntity> findByStatus(RagIndexStatus status);
    List<RagIndexStateEntity> findByLibraryId(Long libraryId);
    void deleteByBookFileId(Long bookFileId);
}
