package ru.oparin.solution.service.events;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import ru.oparin.solution.exception.WbApiUnauthorizedScopeException;
import ru.oparin.solution.model.WbApiEvent;
import ru.oparin.solution.service.CabinetService;
import ru.oparin.solution.service.events.payload.WbPromotionNormQueryItemPayload;
import ru.oparin.solution.service.events.payload.WbPromotionNormQueryStatsBatchPayload;
import ru.oparin.solution.service.sync.WbPromotionCampaignSyncService;
import ru.oparin.solution.service.sync.WbPromotionCampaignSyncService.NormQueryPair;

import java.util.ArrayList;
import java.util.List;

/**
 * Один HTTP-запрос статистики поисковых кластеров.
 * Событие без {@code items} раскладывается на чанки пар advertId/nmId.
 */
@Component("promotionNormQueryStatsBatchEventExecutor")
@RequiredArgsConstructor
@Slf4j
public class WbPromotionNormQueryStatsBatchEventExecutor implements WbApiEventExecutor {

    private final WbApiEventService eventService;
    private final CabinetService cabinetService;
    private final WbPromotionCampaignSyncService promotionCampaignSyncService;

    @Override
    public WbApiEventExecutionResult execute(WbApiEvent event) {
        WbPromotionNormQueryStatsBatchPayload payload =
                eventService.readPayload(event, WbPromotionNormQueryStatsBatchPayload.class);
        var cabinet = cabinetService.findByIdWithUserOrThrow(event.getCabinet().getId());
        if (cabinet.getApiKey() == null || cabinet.getApiKey().isBlank()) {
            return WbApiEventExecutionResult.finalError("У кабинета отсутствует API ключ");
        }
        try {
            if (payload.items() == null) {
                eventService.enqueuePromotionNormQueryItemChunks(
                        cabinet.getId(), payload, event.getTriggerSource(), event.getPriority());
                log.info(
                        "PROMOTION_NORMQUERY_STATS_BATCH без items разложен по чанкам, cabinetId={}, eventId={}",
                        cabinet.getId(),
                        event.getId()
                );
            } else {
                promotionCampaignSyncService.loadAndSaveNormQueryStatsChunk(
                        cabinet.getApiKey(),
                        toPairs(payload.items()),
                        payload.dateFrom(),
                        payload.dateTo()
                );
            }
            if (!eventService.hasOtherActivePromotionNormQueryStatsBatches(
                    cabinet.getId(),
                    event.getId(),
                    payload.dateFrom(),
                    payload.dateTo()
            )) {
                eventService.tryFinalizeMain(cabinet.getId(), event.getId());
            }
            return WbApiEventExecutionResult.completedSuccessfully();
        } catch (WbApiUnauthorizedScopeException e) {
            return WbApiEventExecutionResult.finalError(e.getMessage());
        } catch (Exception e) {
            return WbEventExecutionErrors.wrapDeferOrRetryable(e);
        }
    }

    private static List<NormQueryPair> toPairs(List<WbPromotionNormQueryItemPayload> items) {
        List<NormQueryPair> pairs = new ArrayList<>();
        if (items == null) {
            return pairs;
        }
        for (WbPromotionNormQueryItemPayload item : items) {
            if (item == null || item.advertId() == null || item.nmId() == null) {
                continue;
            }
            pairs.add(new NormQueryPair(item.advertId(), item.nmId()));
        }
        return pairs;
    }
}
