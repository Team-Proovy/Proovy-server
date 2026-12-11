package com.proovy.domain.note.repository;

import com.proovy.domain.note.entity.Note;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;

public interface NoteRepository extends JpaRepository<Note, Long> {

    List<Note> findByUserIdOrderByCreatedAtDesc(Long userId);

    long countByUserId(Long userId);

    @Query("SELECT n FROM Note n WHERE n.user.id = :userId " +
           "AND LOWER(n.title) LIKE LOWER(CONCAT('%', :keyword, '%')) " +
           "ORDER BY n.createdAt DESC")
    List<Note> searchByTitleKeyword(@Param("userId") Long userId, @Param("keyword") String keyword);

    /**
     * 노트 제목 또는 파일명으로 검색 (스토리지용)
     * ILIKE: PostgreSQL case-insensitive LIKE (한글/영문 모두 지원)
     */
    @Query(value = """
            SELECT DISTINCT n.* FROM notes n
            LEFT JOIN assets a
                   ON a.note_id = n.note_id
                  AND a.purpose = 'NOTE_ASSET'
                  AND a.status <> 'FAILED'
            WHERE n.user_id = :userId
              AND (n.title ILIKE '%' || :keyword || '%'
                   OR a.file_name ILIKE '%' || :keyword || '%')
            ORDER BY n.created_at DESC
            """, nativeQuery = true)
    List<Note> searchByTitleOrFileName(@Param("userId") Long userId, @Param("keyword") String keyword);

    /**
     * Note 단위 자산 용량 예약/확정/삭제 직렬화용 행 잠금 (RunAssetDeletionGuard와 동일한 FOR NO KEY UPDATE).
     */
    @Query(value = "SELECT note_id FROM notes WHERE note_id = :noteId FOR NO KEY UPDATE", nativeQuery = true)
    Long lockByIdForNoKeyUpdate(@Param("noteId") Long noteId);

    /**
     * 사용자의 노트 목록 페이지네이션 조회
     */
    Page<Note> findByUserId(Long userId, Pageable pageable);

    /**
     * 특정 사용자의 모든 노트 삭제 (회원 탈퇴용)
     */
    @Modifying(clearAutomatically = true)
    @Query("DELETE FROM Note n WHERE n.user.id = :userId")
    void deleteAllByUserId(@Param("userId") Long userId);

    /**
     * 특정 사용자의 모든 노트 ID 조회
     */
    @Query("SELECT n.id FROM Note n WHERE n.user.id = :userId")
    List<Long> findIdsByUserId(@Param("userId") Long userId);
}
