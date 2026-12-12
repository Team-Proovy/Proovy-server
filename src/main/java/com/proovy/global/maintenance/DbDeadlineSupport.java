package com.proovy.global.maintenance;

import com.proovy.global.exception.BusinessException;
import com.proovy.global.response.ErrorCode;
import jakarta.persistence.EntityManager;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 유지보수 Job의 절대 {@code deadlineNanos}와 무제한 일반 사용자 호출({@link Long#MAX_VALUE})을
 * 명확히 구분하고, 복수 SQL·잠금 단계마다 남은 wall-clock 예산을 PostgreSQL 로컬
 * {@code lock_timeout}/{@code statement_timeout}으로 재적용하는 공용 유틸리티.
 *
 * <p>만료된 Job 예산({@code remaining <= 0})을 {@code 0}으로 묵살해 무제한 폴백 실행하는 오류를 원천 차단한다.
 */
public final class DbDeadlineSupport {

    public static final long MAX_SINGLE_STATEMENT_TIMEOUT_MS = 30_000L;

    public static final class DeadlineExceededException extends BusinessException {
        private DeadlineExceededException() {
            super(ErrorCode.COMMON500);
        }
    }

    public static DeadlineExceededException deadlineExceeded() {
        return new DeadlineExceededException();
    }

    private DbDeadlineSupport() {
    }

    public static boolean isBounded(long deadlineNanos) {
        return deadlineNanos != Long.MAX_VALUE;
    }

    public static boolean isExpired(long deadlineNanos, LongSupplier clock) {
        if (!isBounded(deadlineNanos)) {
            return false;
        }
        LongSupplier c = clock != null ? clock : System::nanoTime;
        return c.getAsLong() >= deadlineNanos;
    }

    /**
     * bounded 호출이면 남은 밀리초(만료 시 {@code 0L}), 무제한 호출이면 {@code unboundedDefaultMs}를 반환한다.
     */
    public static long remainingMs(long deadlineNanos, LongSupplier clock, long unboundedDefaultMs) {
        if (!isBounded(deadlineNanos)) {
            return Math.max(1L, unboundedDefaultMs);
        }
        LongSupplier c = clock != null ? clock : System::nanoTime;
        long remNanos = deadlineNanos - c.getAsLong();
        if (remNanos <= 0L) {
            return 0L;
        }
        return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remNanos));
    }

    /**
     * Throws when a bounded call has already exhausted its budget.
     */
    public static long requireRemainingMs(long deadlineNanos, LongSupplier clock, long unboundedDefaultMs) {
        long rem = remainingMs(deadlineNanos, clock, unboundedDefaultMs);
        if (rem <= 0L) {
            throw new DeadlineExceededException();
        }
        return rem;
    }

    public static boolean isPostgresTimeout(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SQLException sql) {
                String state = sql.getSQLState();
                if ("55P03".equals(state) || "57014".equals(state)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean isBudgetExhaustion(Throwable failure, long deadlineNanos, LongSupplier clock) {
        return failure instanceof DeadlineExceededException
                || (isBounded(deadlineNanos) && isPostgresTimeout(failure)
                    && remainingMs(deadlineNanos, clock, 1L) <= 1L);
    }

    /**
     * 현재 JPA 트랜잭션에 남은 wall-clock 예산 기반 {@code lock_timeout}·{@code statement_timeout}을 재적용한다.
     * 복수 잠금/SQL이 이어지는 트랜잭션에서는 각 잠금 직전에 호출하여 누적 대기가 절대 deadline을 넘지 못하게 한다.
     */
    public static long applyToEntityManager(
            EntityManager entityManager, long deadlineNanos, LongSupplier clock, long unboundedDefaultMs) {
        long rem = requireRemainingMs(deadlineNanos, clock, unboundedDefaultMs);
        if (entityManager != null) {
            long timeoutMs = Math.max(1L, Math.min(rem, MAX_SINGLE_STATEMENT_TIMEOUT_MS));
            entityManager.createNativeQuery("""
                    SELECT set_config('lock_timeout', :val, true),
                           set_config('statement_timeout', :val, true)
                    """)
                    .setParameter("val", timeoutMs + "ms")
                    .getSingleResult();
            requireRemainingMs(deadlineNanos, clock, unboundedDefaultMs);
        }
        return rem;
    }

    /**
     * 현재 JDBC 트랜잭션에 남은 wall-clock 예산 기반 {@code lock_timeout}·{@code statement_timeout}을 재적용한다.
     */
    public static long applyToJdbc(
            JdbcTemplate jdbcTemplate, long deadlineNanos, LongSupplier clock, long unboundedDefaultMs) {
        long rem = requireRemainingMs(deadlineNanos, clock, unboundedDefaultMs);
        if (jdbcTemplate != null) {
            long timeoutMs = Math.max(1L, Math.min(rem, MAX_SINGLE_STATEMENT_TIMEOUT_MS));
            jdbcTemplate.queryForMap("""
                    SELECT set_config('lock_timeout', ?, true) AS lock_budget,
                           set_config('statement_timeout', ?, true) AS statement_budget
                    """, timeoutMs + "ms", timeoutMs + "ms");
            requireRemainingMs(deadlineNanos, clock, unboundedDefaultMs);
        }
        return rem;
    }
}
