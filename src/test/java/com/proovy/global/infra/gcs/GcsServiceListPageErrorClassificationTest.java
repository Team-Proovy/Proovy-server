package com.proovy.global.infra.gcs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.google.cloud.storage.Storage;
import com.google.cloud.storage.StorageException;
import com.proovy.global.exception.BusinessException;
import com.proovy.global.response.ErrorCode;
import org.junit.jupiter.api.Test;

class GcsServiceListPageErrorClassificationTest {

    @Test
    void listObjectsPageMapsOnlyExplicit400PageTokenErrorsToInvalidPageTokenExceptionAndPreservesGeneric400AsCommon500() {
        Storage storage = mock(Storage.class);
        GcsServiceImpl gcs = new GcsServiceImpl(storage, "test-bucket", null, GcsLocalSigning.disabled());

        // 1) pageToken/page_token/location=pageToken이 명시된 HTTP 400만 무효 커서로 분류
        StorageException locationPageToken400 = mock(StorageException.class);
        when(locationPageToken400.getCode()).thenReturn(400);
        when(locationPageToken400.getReason()).thenReturn("invalid");
        when(locationPageToken400.getLocation()).thenReturn("pageToken");
        when(locationPageToken400.getMessage()).thenReturn("Invalid value");

        for (StorageException explicitTokenEx : new StorageException[] {
                new StorageException(400, "Invalid value for pageToken", "invalid", null),
                new StorageException(400, "Invalid page_token provided", "invalidArgument", null),
                new StorageException(400, "Expired page token", "invalid", null),
                new StorageException(400, "Bad continuation token", "invalid", null),
                locationPageToken400
        }) {
            when(storage.list(eq("test-bucket"), any(Storage.BlobListOption[].class)))
                    .thenThrow(explicitTokenEx);
            assertThatThrownBy(() -> gcs.listObjectsPage("users/", "expired-tok", 200))
                    .isInstanceOf(GcsService.InvalidPageTokenException.class);
            assertThat(GcsServiceImpl.isInvalidPageTokenError(explicitTokenEx)).isTrue();
        }

        // 2) pageToken 근거가 없는 일반 HTTP 400(버킷·prefix·일반 invalid/invalidArgument/invalid value)은
        //    커서를 지우지 않고 일반 COMMON500으로 전파한다
        StorageException locationPrefix400 = mock(StorageException.class);
        when(locationPrefix400.getCode()).thenReturn(400);
        when(locationPrefix400.getReason()).thenReturn("invalid");
        when(locationPrefix400.getLocation()).thenReturn("prefix");
        when(locationPrefix400.getMessage()).thenReturn("Invalid value for prefix");

        for (StorageException generic400 : new StorageException[] {
                new StorageException(400, "Invalid argument", "invalid", null),
                new StorageException(400, "Invalid value", "invalidArgument", null),
                new StorageException(400, "Invalid bucket name", "invalid", null),
                locationPrefix400
        }) {
            when(storage.list(eq("test-bucket"), any(Storage.BlobListOption[].class)))
                    .thenThrow(generic400);
            assertThatThrownBy(() -> gcs.listObjectsPage("users/", "live-tok", 200))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.COMMON500);
            assertThat(GcsServiceImpl.isInvalidPageTokenError(generic400)).isFalse();
        }

        // 3) 503/429/0/403 등 일시적·권한 오류도 커서 초기화 예외가 아니라 COMMON500으로 유지한다
        for (StorageException transientEx : new StorageException[] {
                new StorageException(503, "Backend Error", "backendError", null),
                new StorageException(429, "Too Many Requests", "rateLimitExceeded", null),
                new StorageException(0, "Connection reset", null, null),
                new StorageException(403, "Forbidden", "forbidden", null)
        }) {
            when(storage.list(eq("test-bucket"), any(Storage.BlobListOption[].class)))
                    .thenThrow(transientEx);
            assertThatThrownBy(() -> gcs.listObjectsPage("users/", "live-tok", 200))
                    .isInstanceOf(BusinessException.class)
                    .extracting(e -> ((BusinessException) e).getErrorCode())
                    .isEqualTo(ErrorCode.COMMON500);
        }

        // 4) pageToken이 null일 때 400은 커서 무효가 아니라 일반 COMMON500으로 전파한다
        StorageException invalidToken400 = new StorageException(400, "Invalid value for pageToken", "invalid", null);
        when(storage.list(eq("test-bucket"), any(Storage.BlobListOption[].class)))
                .thenThrow(invalidToken400);
        assertThatThrownBy(() -> gcs.listObjectsPage("users/", null, 200))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.COMMON500);

        // 5) pageToken이 있는데 storage.list가 null을 반환하면 완료로 오판하지 않고 COMMON500 실패 전파
        when(storage.list(eq("test-bucket"), any(Storage.BlobListOption[].class))).thenReturn(null);
        assertThatThrownBy(() -> gcs.listObjectsPage("users/", "live-tok", 200))
                .isInstanceOf(BusinessException.class)
                .extracting(e -> ((BusinessException) e).getErrorCode())
                .isEqualTo(ErrorCode.COMMON500);
    }
}
