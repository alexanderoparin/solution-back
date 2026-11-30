package ru.oparin.solution.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.Role;
import ru.oparin.solution.model.WbProductCard;
import ru.oparin.solution.service.CabinetService;
import ru.oparin.solution.service.WbProductCardService;
import ru.oparin.solution.service.events.WbApiEventService;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Objects;

/**
 * Дневное обновление воронки продаж WB (батчи до 20 nmId) без полного синка.
 * Только «вчера»: ночью WB часто отдаёт неполные данные за вчера, утром/днём — уже ок.
 * Ночной полный прогон (7 дней) остаётся в {@link AnalyticsScheduler} в 01:00.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WbFunnelScheduler {

    private static final String TRIGGER = "SCHEDULED_FUNNEL";
    private static final ZoneId ZONE = ZoneId.of("Europe/Moscow");

    private final CabinetService cabinetService;
    private final WbProductCardService productCardService;
    private final WbApiEventService eventService;

    /**
     * В 07:00 и 13:00 МСК — воронка только за вчера по кабинетам с валидным ключом.
     */
    @Scheduled(cron = "0 0 7,13 * * ?")
    @SchedulerLock(name = "wbFunnelDaytime", lockAtLeastFor = "PT1M", lockAtMostFor = "PT2H")
    public void enqueueFunnelSync() {
        List<Cabinet> cabinets = cabinetService.findCabinetsWithApiKeyAndUser(Role.USER);
        if (cabinets.isEmpty()) {
            log.info("Sync воронки: нет кабинетов с валидным ключом");
            return;
        }

        LocalDate yesterday = LocalDate.now(ZONE).minusDays(1);
        int cabinetsWithCards = 0;
        int eventsHint = 0;

        for (Cabinet cabinet : cabinets) {
            List<Long> nmIds = productCardService.findByCabinetId(cabinet.getId()).stream()
                    .map(WbProductCard::getNmId)
                    .filter(Objects::nonNull)
                    .distinct()
                    .toList();
            if (nmIds.isEmpty()) {
                continue;
            }
            cabinetsWithCards++;
            eventsHint += (nmIds.size() + 19) / 20;
            eventService.enqueueAnalyticsSalesFunnelEvents(
                    cabinet.getId(),
                    nmIds,
                    yesterday,
                    yesterday,
                    false,
                    TRIGGER
            );
        }

        log.info(
                "Sync воронки (07:00/13:00): кабинетов {}, с карточками {}, дата {}, ориентир батчей ~{}",
                cabinets.size(),
                cabinetsWithCards,
                yesterday,
                eventsHint
        );
    }
}
