package ru.oparin.solution.service.events;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.WbApiEvent;
import ru.oparin.solution.model.WbProductCard;
import ru.oparin.solution.service.CabinetService;
import ru.oparin.solution.service.WbProductCardService;
import ru.oparin.solution.service.events.payload.WbAnalyticsSalesFunnelPayload;
import ru.oparin.solution.service.sync.WbProductCardAnalyticsLoadService;

import java.util.ArrayList;
import java.util.List;

/**
 * Исполнитель воронки продаж: один WB-запрос на батч nmId из payload.
 */
@Component("analyticsSalesFunnelEventExecutor")
@RequiredArgsConstructor
@Slf4j
public class WbAnalyticsSalesFunnelEventExecutor implements WbApiEventExecutor {

    private final WbApiEventService eventService;
    private final WbProductCardService productCardService;
    private final CabinetService cabinetService;
    private final WbProductCardAnalyticsLoadService analyticsLoadService;

    @Override
    public WbApiEventExecutionResult execute(WbApiEvent event) {
        WbAnalyticsSalesFunnelPayload payload = eventService.readPayload(event, WbAnalyticsSalesFunnelPayload.class);
        long eventCabinetId = event.getCabinet().getId();
        List<Long> nmIds = payload.resolvedNmIds();
        if (nmIds.isEmpty()) {
            return WbApiEventExecutionResult.finalError("В payload воронки нет nmId/nmIds");
        }

        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(eventCabinetId);
        if (cabinet.getApiKey() == null || cabinet.getApiKey().isBlank()) {
            return WbApiEventExecutionResult.finalError("У кабинета отсутствует API ключ");
        }

        List<WbProductCard> cards = new ArrayList<>();
        List<Long> missing = new ArrayList<>();
        for (Long nmId : nmIds) {
            productCardService.findByNmIdAndCabinetId(nmId, eventCabinetId)
                    .ifPresentOrElse(cards::add, () -> missing.add(nmId));
        }
        if (!missing.isEmpty()) {
            log.warn(
                    "Воронка: карточки не найдены для cabinetId={}, nmIds={}",
                    eventCabinetId,
                    missing
            );
        }
        if (cards.isEmpty()) {
            return WbApiEventExecutionResult.finalError(
                    "Карточки не найдены для nmIds=" + nmIds + " (cabinetId=" + eventCabinetId + ")");
        }

        try {
            analyticsLoadService.loadAnalyticsForCards(
                    cards, cabinet.getApiKey(), payload.dateFrom(), payload.dateTo());
            eventService.tryFinalizeMain(eventCabinetId, event.getId());
            return WbApiEventExecutionResult.completedSuccessfully();
        } catch (Exception e) {
            return WbEventExecutionErrors.wrapDeferOrRetryable(e);
        }
    }
}
