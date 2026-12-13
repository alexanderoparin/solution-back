package ru.oparin.solution.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import ru.oparin.solution.service.events.OzonApiEventService;

/**
 * Планировщик повторного запуска финально-ошибочных Ozon API событий.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class OzonApiEventsRetryScheduler {

    /** Сколько FAILED_FINAL поднимаем за один прогон. */
    private static final int AUTO_RETRY_BATCH_LIMIT = 15;

    private final OzonApiEventService ozonApiEventService;

    /**
     * Поднимает ограниченную пачку «свежих» FAILED_FINAL (без auth и без attempt ≫ max).
     */
    @Scheduled(cron = "0 0 */6 * * ?")
    @SchedulerLock(name = "ozonApiEventsRetryFailedFinalHourly", lockAtLeastFor = "PT5S", lockAtMostFor = "PT10M")
    @Transactional
    public void retryFailedFinalEventsHourly() {
        int updated = ozonApiEventService.retryEligibleFailedFinalForSchedule(AUTO_RETRY_BATCH_LIMIT);
        if (updated > 0) {
            log.info("Авто-retry Ozon API событий: переведено из FAILED_FINAL в CREATED: {}", updated);
        }
    }
}
