package ru.oparin.solution.dto.analytics;

/**
 * Результат попытки запуска или паузы РК по расписанию.
 */
public record ScheduleControlAttemptResult(
        ScheduleControlOutcome outcome,
        Long eventId,
        String message
) {
    public static ScheduleControlAttemptResult directSuccess() {
        return new ScheduleControlAttemptResult(ScheduleControlOutcome.DIRECT_SUCCESS, null, null);
    }

    public static ScheduleControlAttemptResult enqueued(Long eventId) {
        return new ScheduleControlAttemptResult(ScheduleControlOutcome.ENQUEUED, eventId, null);
    }

    public static ScheduleControlAttemptResult skippedPending() {
        return new ScheduleControlAttemptResult(ScheduleControlOutcome.SKIPPED_ALREADY_PENDING, null, null);
    }

    /**
     * Start/pause ушёл на WB, но целевой статус ещё не подтверждён — без FAILED и без блокировки по бюджету.
     *
     * @param message пояснение для логов (в историю РК не пишется)
     */
    public static ScheduleControlAttemptResult pendingActivation(String message) {
        return new ScheduleControlAttemptResult(ScheduleControlOutcome.PENDING_ACTIVATION, null, message);
    }

    public static ScheduleControlAttemptResult failed(String message) {
        return new ScheduleControlAttemptResult(ScheduleControlOutcome.FAILED, null, message);
    }
}
