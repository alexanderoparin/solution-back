package ru.oparin.solution.service.events;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import ru.oparin.solution.exception.WbApiUnauthorizedScopeException;
import ru.oparin.solution.model.WbApiEvent;
import ru.oparin.solution.service.CabinetService;
import ru.oparin.solution.service.events.payload.WbPromotionStatsBatchPayload;
import ru.oparin.solution.service.sync.WbPromotionCampaignSyncService;
import ru.oparin.solution.util.WbSyncPeriods;

import java.time.LocalDate;
import java.util.List;

/**
 * Fullstats одного батча кампаний за короткое окно дат.
 * Событие без окна запроса раскладывается на куски периода.
 */
@Component("promotionStatsBatchEventExecutor")
@RequiredArgsConstructor
@Slf4j
public class WbPromotionStatsBatchEventExecutor implements WbApiEventExecutor {

    private final WbApiEventService eventService;
    private final CabinetService cabinetService;
    private final WbPromotionCampaignSyncService promotionCampaignSyncService;

    @Override
    public WbApiEventExecutionResult execute(WbApiEvent event) {
        WbPromotionStatsBatchPayload payload = eventService.readPayload(event, WbPromotionStatsBatchPayload.class);
        var cabinet = cabinetService.findByIdWithUserOrThrow(event.getCabinet().getId());
        if (cabinet.getApiKey() == null || cabinet.getApiKey().isBlank()) {
            return WbApiEventExecutionResult.finalError("У кабинета отсутствует API ключ");
        }
        try {
            LocalDate requestFrom = payload.requestDateFrom();
            LocalDate requestTo = payload.requestDateTo();
            if (requestFrom == null || requestTo == null) {
                List<WbSyncPeriods.DateRange> dateChunks = WbSyncPeriods.splitInclusive(
                        payload.dateFrom(), payload.dateTo(), WbSyncPeriods.PROMOTION_STATS_REQUEST_DAYS);
                if (dateChunks.size() > 1) {
                    eventService.enqueuePromotionStatsDateChunks(
                            cabinet.getId(), payload, event.getTriggerSource(), event.getPriority());
                    log.info(
                            "PROMOTION_STATS_BATCH без окна дат разложен на {} кусков, cabinetId={}, eventId={}",
                            dateChunks.size(),
                            cabinet.getId(),
                            event.getId()
                    );
                    scheduleNormQueryIfWaveComplete(cabinet.getId(), event, payload);
                    return WbApiEventExecutionResult.completedSuccessfully();
                }
                requestFrom = payload.dateFrom();
                requestTo = payload.dateTo();
            }
            promotionCampaignSyncService.loadAndSaveStatisticsBatch(
                    cabinet.getUser(),
                    cabinet.getApiKey(),
                    payload.campaignIds(),
                    requestFrom,
                    requestTo
            );
            scheduleNormQueryIfWaveComplete(cabinet.getId(), event, payload);
            return WbApiEventExecutionResult.completedSuccessfully();
        } catch (WbApiUnauthorizedScopeException e) {
            return WbApiEventExecutionResult.finalError(e.getMessage());
        } catch (Exception e) {
            return WbEventExecutionErrors.wrapDeferOrRetryable(e);
        }
    }

    private void scheduleNormQueryIfWaveComplete(
            Long cabinetId,
            WbApiEvent event,
            WbPromotionStatsBatchPayload payload
    ) {
        if (!eventService.hasOtherActivePromotionStatsBatches(
                cabinetId,
                event.getId(),
                payload.dateFrom(),
                payload.dateTo()
        )) {
            eventService.schedulePromotionNormQueryStatsIfReady(
                    cabinetId,
                    payload.dateFrom(),
                    payload.dateTo(),
                    payload.includeStocks(),
                    event.getTriggerSource(),
                    event.getId()
            );
        }
    }
}
