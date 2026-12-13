package ru.oparin.solution.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.oparin.solution.service.retention.RetentionCleanupService;

/**
 * Еженедельная очистка устаревших данных крупных таблиц (retention).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RetentionCleanupScheduler {

    private final RetentionCleanupService retentionCleanupService;

    @Value("${app.retention-cleanup.enabled:true}")
    private boolean cleanupEnabled;

    /**
     * Каждое воскресенье в 20:00 МСК удаляет устаревшие строки по зарегистрированным задачам.
     */
    @Scheduled(cron = "0 0 20 ? * SUN", zone = "Europe/Moscow")
    @SchedulerLock(name = "retentionCleanupWeekly", lockAtLeastFor = "PT1M", lockAtMostFor = "PT3H")
    public void cleanupExpiredRows() {
        if (!cleanupEnabled) {
            log.info("Retention cleanup: пропуск (app.retention-cleanup.enabled=false)");
            return;
        }
        retentionCleanupService.cleanupAll();
    }
}
