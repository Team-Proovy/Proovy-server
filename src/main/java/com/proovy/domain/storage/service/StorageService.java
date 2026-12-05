package com.proovy.domain.storage.service;

import com.proovy.domain.asset.entity.Asset;
import com.proovy.domain.asset.entity.AssetPurpose;
import com.proovy.domain.asset.entity.AssetStatus;
import com.proovy.domain.asset.index.AssetIndexCoordinationService;
import com.proovy.domain.asset.index.AssetIndexStatusView;
import com.proovy.domain.asset.repository.AssetRepository;
import com.proovy.domain.asset.service.StorageCleanupOutboxService;
import com.proovy.domain.note.entity.Note;
import com.proovy.domain.note.repository.NoteRepository;
import com.proovy.domain.storage.dto.request.BulkDeleteRequest;
import com.proovy.domain.storage.dto.response.AssetSummaryDto;
import com.proovy.domain.storage.dto.response.BulkDeleteResponse;
import com.proovy.domain.storage.dto.response.NoteStorageDto;
import com.proovy.domain.storage.dto.response.StorageResponse;
import com.proovy.domain.user.entity.PlanType;
import com.proovy.domain.user.entity.UserPlan;
import com.proovy.domain.user.repository.UserPlanRepository;
import com.proovy.domain.user.repository.UserRepository;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.infra.gcs.GcsService;
import com.proovy.global.response.ErrorCode;
import com.proovy.domain.run.admission.RunAssetDeletionGuard;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.stream.Collectors;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional(readOnly = true)
public class StorageService {

    private final AssetRepository assetRepository;
    private final UserRepository userRepository;
    private final NoteRepository noteRepository;
    private final UserPlanRepository userPlanRepository;
    private final GcsService s3Service;
    private final RunAssetDeletionGuard runAssetDeletionGuard;
    private final StorageCleanupOutboxService storageCleanupOutboxService;
    private final AssetIndexCoordinationService assetIndexCoordinationService;

    @PersistenceContext
    private EntityManager entityManager;

    /**
     * 자산 일괄 삭제
     * TODO: JWT 인증 구현 후 @AuthenticationPrincipal로 userId 추출
     *
     * @param userId 사용자 ID (현재는 파라미터로 전달, 추후 JWT에서 추출)
     * @param request 삭제할 자산 ID 목록
     * @return 삭제된 자산 정보
     */
    @Transactional
    public BulkDeleteResponse bulkDeleteAssets(Long userId, BulkDeleteRequest request) {
        List<Long> assetIds = request.assetIds();

        // 자산 존재 여부 확인
        List<Asset> assets = assetRepository.findAllByIdIn(assetIds);
        if (assets.size() != assetIds.size()) {
            throw new BusinessException(ErrorCode.STORAGE4001);
        }

        // 권한 검증 (본인 소유 자산만 삭제 가능)
        long ownedCount = assetRepository.countByIdInAndUserId(assetIds, userId);
        if (ownedCount != assetIds.size()) {
            throw new BusinessException(ErrorCode.STORAGE4031);
        }

        // run이 의존한 asset은 hard delete할 수 없다 (S13 DELETING 전환 전, 접수와 같은 Note 잠금 순서)
        runAssetDeletionGuard.requireNoRunDependency(assets.stream().map(Asset::getNoteId).toList(), assetIds);

        // Note 잠금 획득 후 L1 캐시를 비우고 최신 자산 상태·키를 재조회한다.
        if (entityManager != null) {
            entityManager.clear();
        }
        List<Asset> freshAssets = assetRepository.findAllByIdIn(assetIds);
        if (freshAssets.size() != assetIds.size()) {
            throw new BusinessException(ErrorCode.STORAGE4001);
        }

        List<StorageCleanupOutboxService.CleanupTarget> cleanupTargets =
                storageCleanupOutboxService.collectTargets(freshAssets);
        long totalFileSize = freshAssets.stream()
                .mapToLong(Asset::getFileSize)
                .sum();

        // 진행 중인 Note Asset PDF 색인 job 취소 + Brain revoke 영속 outbox 적재
        assetIndexCoordinationService.cancelAndScheduleRevokeInCurrentTx(freshAssets, "asset_deleted");

        // DB에서 자산 삭제
        assetRepository.deleteAllInBatch(freshAssets);

        // 영속 cleanup outbox 등록 및 커밋 후 즉시 삭제 시도 (staging/pendingConfirmed 포함, 미만료 write window 보호)
        storageCleanupOutboxService.enqueueAndScheduleAfterCommit(cleanupTargets);

        // 스토리지 용량 반환 로깅
        log.info("[Storage] 사용자 {} - {} 개 파일 삭제, 용량 반환: {} bytes",
                userId, freshAssets.size(), totalFileSize);

        return BulkDeleteResponse.of(assetIds);
    }

    /**
     * 스토리지 사용량 조회
     * TODO: JWT 인증 구현 후 @AuthenticationPrincipal로 userId 추출
     *
     * @param userId 사용자 ID
     * @param keyword 검색어 (선택, 최소 2자 이상)
     * @return 스토리지 사용량 정보
     */
    public StorageResponse getStorageUsage(Long userId, String keyword) {
        // 사용자 존재 확인
        userRepository.findById(userId)
                .orElseThrow(() -> new BusinessException(ErrorCode.USER4041));

        // 검색어 유효성 검증 (있는 경우)
        if (keyword != null && !keyword.isBlank() && keyword.length() < 2) {
            throw new BusinessException(ErrorCode.STORAGE4003);
        }

        // 플랜 정보 조회 (없으면 FREE 플랜)
        UserPlan userPlan = userPlanRepository.findActiveByUserId(userId)
                .orElse(null);
        PlanType planType = userPlan != null ? userPlan.getPlanType() : PlanType.FREE;
        boolean isActive = userPlan != null ? userPlan.getIsActive() : true;

        // 노트 목록 조회 (검색어 있으면 노트 제목 또는 파일명으로 필터링)
        List<Note> notes;
        if (keyword != null && !keyword.isBlank()) {
            notes = noteRepository.searchByTitleOrFileName(userId, keyword);
        } else {
            notes = noteRepository.findByUserIdOrderByCreatedAtDesc(userId);
        }

        // 전체 보관함(NOTE_ASSET) 조회 (실패 업로드 정리 추적 행 및 TURN_ATTACHMENT 제외)
        List<Asset> allAssets = assetRepository.findAllByUserId(userId).stream()
                .filter(asset -> asset.getStatus() != AssetStatus.FAILED)
                .filter(asset -> asset.getPurpose() == AssetPurpose.NOTE_ASSET)
                .toList();

        Map<Long, AssetIndexStatusView> indexStatuses = assetIndexCoordinationService.getStatusesForAssets(allAssets);

        // 노트별 자산 그룹화
        Map<Long, List<Asset>> assetsByNoteId = allAssets.stream()
                .collect(Collectors.groupingBy(Asset::getNoteId));

        // 전체 사용량 계산 (bytes 단위 그대로 유지)
        long totalUsedBytes = allAssets.stream()
                .mapToLong(Asset::getFileSize)
                .sum();

        // 노트별 스토리지 DTO 생성
        String lowerKeyword = (keyword != null && !keyword.isBlank()) ? keyword.toLowerCase() : null;

        List<NoteStorageDto> noteStorageDtos = notes.stream()
                .map(note -> {
                    List<Asset> noteAssets = assetsByNoteId.getOrDefault(note.getId(), List.of());

                    // 노트 제목이 검색어와 매치되는지 확인
                    boolean titleMatches = lowerKeyword != null &&
                            note.getTitle().toLowerCase().contains(lowerKeyword);

                    // 자산 DTO 변환 (썸네일 URL 생성 포함)
                    // 노트 제목이 매치되면 모든 파일 표시, 아니면 파일명 필터링
                    List<AssetSummaryDto> assetDtos = noteAssets.stream()
                            .filter(asset -> lowerKeyword == null || titleMatches ||
                                    asset.getFileName().toLowerCase().contains(lowerKeyword))
                            .map(asset -> {
                                String thumbnailUrl = s3Service.getThumbnailUrl(asset.getThumbnailObjectKey());
                                return AssetSummaryDto.of(asset, thumbnailUrl, indexStatuses.get(asset.getId()));
                            })
                            .toList();

                    // 노트별 사용량 계산
                    long noteUsedBytes = noteAssets.stream()
                            .mapToLong(Asset::getFileSize)
                            .sum();
                    int noteUsedMb = noteUsedBytes == 0 ? 0 :
                            Math.max(1, (int) Math.round((double) noteUsedBytes / (1024 * 1024)));

                    return NoteStorageDto.of(note.getId(), note.getTitle(), noteUsedMb, assetDtos);
                })
                .toList();

        return StorageResponse.of(
                totalUsedBytes,  // bytes 단위로 전달
                planType.getStorageLimitMb(),
                planType.getJsonValue(),
                isActive,
                noteStorageDtos
        );
    }
}
