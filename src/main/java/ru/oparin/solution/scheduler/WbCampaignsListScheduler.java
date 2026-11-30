package ru.oparin.solution.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.Role;
import ru.oparin.solution.service.CabinetService;
import ru.oparin.solution.service.events.WbApiEventService;

import java.util.List;

/**
 * Обновление списка рекламных кампаний WB по кабинетам с валидным ключом каждые 30 минут.
 * Только count + adverts (без fullstats/normquery).
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WbCampaignsListScheduler {

    private static final String TRIGGER = "SCHEDULED_CAMPAIGNS_LIST";

    private final CabinetService cabinetService;
    private final WbApiEventService eventService;

    /**
     * Каждые 30 мин в :20 и :50 МСК (в стороне от биддера на :00 и А/Б на :15).
     */
    @Scheduled(cron = "0 20,50 * * * *")
    @SchedulerLock(name = "wbCampaignsListHalfHourly", lockAtLeastFor = "PT1M", lockAtMostFor = "PT25M")
    public void enqueueCampaignsListSync() {
        List<Cabinet> cabinets = cabinetService.findCabinetsWithApiKeyAndUser(Role.USER);
        if (cabinets.isEmpty()) {
            log.info("Sync списка РК: нет кабинетов с валидным ключом");
            return;
        }
        int enqueued = 0;
        for (Cabinet cabinet : cabinets) {
            if (eventService.enqueueCampaignsListSync(cabinet.getId(), TRIGGER)) {
                enqueued++;
            }
        }
        log.info(
                "Sync списка РК (каждые 30 мин): кабинетов {}, поставлено в очередь {}",
                cabinets.size(),
                enqueued
        );
    }
}
