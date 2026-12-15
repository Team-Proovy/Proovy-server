package com.proovy.global.infra.gcs;

import com.proovy.global.exception.BusinessException;
import com.proovy.global.response.ErrorCode;

import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/**
 * 유지보수 Job 등 시간 예산이 제한된 실행 경로에서 실제 GCS 커넥터(connect·헤더·스트림 읽기/쓰기·재시도)로
 * 동일한 절대 deadline을 전파하는 스레드 로컬 컨텍스트.
 *
 * <p>중첩 진입 시 외부(부모) deadline보다 더 느슨하게 연장할 수 없으며, 더 이른 deadline만 적용된다.
 */
public final class GcsDeadlineContext {

    private record Entry(long deadlineNanos, LongSupplier clock) {
        long remainingNanos() {
            return deadlineNanos - clock.getAsLong();
        }

        long remainingMs() {
            long rem = remainingNanos();
            if (rem <= 0L) {
                return 0L;
            }
            return Math.max(1L, TimeUnit.NANOSECONDS.toMillis(rem));
        }

        boolean isExpired() {
            return remainingNanos() <= 0L;
        }
    }

    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    private static final Scope NOOP_SCOPE = () -> {};
    private static final ThreadLocal<Entry> CURRENT = new ThreadLocal<>();

    private GcsDeadlineContext() {
    }

    /**
     * 절대 {@code deadlineNanos}와 시계로 GCS 호출 예산 스코프를 연다.
     * {@code deadlineNanos == Long.MAX_VALUE}이면 무제한(기존 스코프 유지)으로 취급한다.
     */
    public static Scope scope(long deadlineNanos, LongSupplier nanoTimeSupplier) {
        if (deadlineNanos == Long.MAX_VALUE) {
            return NOOP_SCOPE;
        }
        LongSupplier clock = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        Entry previous = CURRENT.get();
        Entry next;
        if (previous != null) {
            long now = clock.getAsLong();
            long effectiveRemaining = Math.min(previous.remainingNanos(), deadlineNanos - now);
            next = new Entry(now + effectiveRemaining, clock);
        } else {
            next = new Entry(deadlineNanos, clock);
        }
        CURRENT.set(next);
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    /**
     * 현재 시점 기준 {@code budgetMs} 밀리초 예산 스코프를 연다.
     */
    public static Scope scopeBudgetMs(long budgetMs) {
        return scopeBudgetMs(budgetMs, System::nanoTime);
    }

    public static Scope scopeBudgetMs(long budgetMs, LongSupplier nanoTimeSupplier) {
        LongSupplier clock = nanoTimeSupplier != null ? nanoTimeSupplier : System::nanoTime;
        long deadlineNanos = clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(Math.max(0L, budgetMs));
        return scope(deadlineNanos, clock);
    }

    /**
     * 활성 deadline 스코프가 있으면 남은 나노초(만료 시 {@code <= 0}), 없으면 {@code null}을 반환한다.
     */
    public static Long remainingNanosOrNull() {
        Entry current = CURRENT.get();
        if (current == null) {
            return null;
        }
        return current.remainingNanos();
    }

    /**
     * 활성 deadline 스코프가 있으면 남은 밀리초(만료 시 {@code 0L}), 없으면 {@code null}을 반환한다.
     */
    public static Long remainingBudgetMsOrNull() {
        Entry current = CURRENT.get();
        if (current == null) {
            return null;
        }
        return current.remainingMs();
    }

    public static boolean isExpired() {
        Entry current = CURRENT.get();
        return current != null && current.isExpired();
    }

    /**
     * 활성 deadline 스코프가 만료되었으면 즉시 {@link BusinessException}({@link ErrorCode#COMMON500})을 던진다.
     * 활성 스코프가 있으면 남은 밀리초(&gt;= 1), 없으면 {@code null}을 반환한다.
     */
    public static Long requireRemainingBudgetMsOrNull() {
        Long remaining = remainingBudgetMsOrNull();
        if (remaining != null && remaining <= 0L) {
            throw new BusinessException(ErrorCode.COMMON500);
        }
        return remaining;
    }
}
