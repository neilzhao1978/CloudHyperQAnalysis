package com.cib.hyperqcloud.jobs;

import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.dao.CannotAcquireLockException;
import static org.assertj.core.api.Assertions.*;

class LockConflictRetryTest {
    @Test void repeatsAStepThatLostADeadlock() {
        var calls = new AtomicInteger();
        String result = JobWorker.retryingLockConflicts(() -> {
            if (calls.incrementAndGet() < JobWorker.LOCK_CONFLICT_ATTEMPTS) throw new CannotAcquireLockException("Deadlock found");
            return "stored";
        });
        assertThat(result).isEqualTo("stored");
        assertThat(calls).hasValue(JobWorker.LOCK_CONFLICT_ATTEMPTS);
    }

    @Test void givesUpAfterTheLastAttempt() {
        var calls = new AtomicInteger();
        assertThatThrownBy(() -> JobWorker.retryingLockConflicts(() -> {
            calls.incrementAndGet();
            throw new CannotAcquireLockException("Deadlock found");
        })).isInstanceOf(CannotAcquireLockException.class);
        assertThat(calls).hasValue(JobWorker.LOCK_CONFLICT_ATTEMPTS);
    }

    @Test void doesNotRepeatOtherFailures() {
        var calls = new AtomicInteger();
        assertThatThrownBy(() -> JobWorker.retryingLockConflicts(() -> {
            calls.incrementAndGet();
            throw new IllegalStateException("not a lock conflict");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(calls).hasValue(1);
    }
}
