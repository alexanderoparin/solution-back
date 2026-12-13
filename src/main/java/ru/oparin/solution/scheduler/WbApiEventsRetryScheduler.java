package ru.oparin.solution.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import ru.oparin.solution.service.events.WbApiEventService;

/**
 * Планировщик повторного запуска финально-ошибочных WB API событий.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WbApiEventsRetryScheduler {

    /**
     * Сколько FAILED_FINAL поднимаем за один прогон (не все хронические таймауты разом).
     */
    private static final int AUTO_RETRY_BATCH_LIMIT = 15;

    private final WbApiEventService wbApiEventService;

    /**
     * Поднимает ограниченную пачку «свежих» FAILED_FINAL (без мёртвых токенов и без attempt ≫ max).
     */
    @Scheduled(cron = "0 0 */6 * * ?")
    @SchedulerLock(name = "wbApiEventsRetryFailedFinalHourly", lockAtLeastFor = "PT5S", lockAtMostFor = "PT10M")
    @Transactional
    public void retryFailedFinalEventsHourly() {
        int updated = wbApiEventService.retryEligibleFailedFinalForSchedule(AUTO_RETRY_BATCH_LIMIT);
        if (updated > 0) {
            log.info("Авто-retry WB API событий: переведено из FAILED_FINAL в CREATED: {}", updated);
        }
    }
}
