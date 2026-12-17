package ru.oparin.solution.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.oparin.solution.service.retention.RetentionVacuumService;

/**
 * Еженедельный {@code VACUUM FULL} по таблицам retention (после DELETE в 20:00).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class RetentionVacuumScheduler {

    private final RetentionVacuumService retentionVacuumService;

    @Value("${app.retention-cleanup.enabled:true}")
    private boolean retentionEnabled;

    @Value("${app.retention-cleanup.vacuum-full-enabled:true}")
    private boolean vacuumFullEnabled;

    /**
     * Каждое воскресенье в 21:00 МСК: VACUUM FULL по таблицам из {@code RetentionCleanupTask}.
     */
    @Scheduled(cron = "0 0 21 ? * SUN", zone = "Europe/Moscow")
    @SchedulerLock(name = "retentionVacuumWeekly", lockAtLeastFor = "PT1M", lockAtMostFor = "PT3H")
    public void vacuumRetentionTables() {
        if (!retentionEnabled || !vacuumFullEnabled) {
            log.info(
                    "Retention vacuum: пропуск (retention.enabled={}, vacuum-full-enabled={})",
                    retentionEnabled,
                    vacuumFullEnabled
            );
            return;
        }
        retentionVacuumService.vacuumAllRetentionTables();
    }
}
