package com.proovy.domain.conversation.repository;

import com.proovy.domain.conversation.entity.TurnAttachment;
import org.springframework.data.jpa.repository.JpaRepository;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface TurnAttachmentRepository extends JpaRepository<TurnAttachment, UUID> {

    List<TurnAttachment> findBySourceMessageIdOrderByAttachmentIndexAsc(UUID sourceMessageId);

    boolean existsByObjectKeyOrThumbnailObjectKey(String objectKey, String thumbnailObjectKey);

    @Query("SELECT t.objectKey, t.thumbnailObjectKey FROM TurnAttachment t " +
           "WHERE t.objectKey IN :keys OR t.thumbnailObjectKey IN :keys")
    List<Object[]> findKeyReferencesIn(@Param("keys") Collection<String> keys);
}
