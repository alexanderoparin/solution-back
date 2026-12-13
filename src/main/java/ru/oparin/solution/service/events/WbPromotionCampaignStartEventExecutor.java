package ru.oparin.solution.service.events;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.oparin.solution.exception.WbApiUnauthorizedScopeException;
import ru.oparin.solution.exception.WbRateLimitDeferException;
import ru.oparin.solution.model.WbApiEvent;
import ru.oparin.solution.model.WbCampaignStatus;
import ru.oparin.solution.model.WbPromotionCampaign;
import ru.oparin.solution.repository.WbPromotionCampaignRepository;
import ru.oparin.solution.service.CabinetService;
import ru.oparin.solution.service.WbPromotionCampaignControlWriteService;
import ru.oparin.solution.service.campaign.WbCampaignScheduleControlNotifier;
import ru.oparin.solution.service.campaign.WbCampaignStartBudgetGuard;
import ru.oparin.solution.service.events.payload.WbPromotionCampaignControlPayload;
import ru.oparin.solution.service.sync.WbPromotionCampaignSyncService;
import ru.oparin.solution.service.wb.WbPromotionApiClient;

import java.util.List;

/**
 * Выполняет запуск рекламной кампании через WB API и обновляет данные в БД.
 */
@Component("promotionCampaignStartEventExecutor")
@RequiredArgsConstructor
public class WbPromotionCampaignStartEventExecutor implements WbApiEventExecutor {

    private final WbApiEventService eventService;
    private final CabinetService cabinetService;
    private final WbPromotionApiClient promotionApiClient;
    private final WbPromotionCampaignSyncService promotionCampaignSyncService;
    private final WbPromotionCampaignControlWriteService promotionControlWriteService;
    private final WbCampaignScheduleControlNotifier scheduleControlNotifier;
    private final WbCampaignStartBudgetGuard startBudgetGuard;
    private final WbPromotionCampaignRepository campaignRepository;

    @Override
    public WbApiEventExecutionResult execute(WbApiEvent event) {
        WbPromotionCampaignControlPayload payload = eventService.readPayload(event, WbPromotionCampaignControlPayload.class);
        if (payload.advertId() == null) {
            return WbApiEventExecutionResult.finalError("Не указан ID кампании");
        }
        var cabinet = cabinetService.findByIdWithUserOrThrow(event.getCabinet().getId());
        if (cabinet.getApiKey() == null || cabinet.getApiKey().isBlank()) {
            return WbApiEventExecutionResult.finalError("У кабинета отсутствует API ключ");
        }
        try {
            // До HTTP/sync: иначе sync ACTIVE попадёт в историю как «на стороннем ресурсе».
            scheduleControlNotifier.rememberExpectedStart(payload.advertId(), cabinet.getId());
            promotionApiClient.startCampaign(cabinet.getApiKey(), payload.advertId());
            promotionCampaignSyncService.loadAndSaveAdvertsBatch(
                    cabinet, cabinet.getApiKey(), List.of(payload.advertId()));
            promotionControlWriteService.clearBlock(cabinet.getId());

            WbCampaignStatus status = campaignRepository
                    .findByAdvertIdAndCabinet_Id(payload.advertId(), cabinet.getId())
                    .map(WbPromotionCampaign::getStatus)
                    .orElse(null);
            if (status != WbCampaignStatus.ACTIVE) {
                // Лаг WB после start (ещё PAUSED) ≠ отсутствие бюджета; повторим событие без блокировки.
                return WbApiEventExecutionResult.retryableError(
                        "Статус на WB после start ещё не ACTIVE: " + status);
            }

            scheduleControlNotifier.onStartSucceededOnWb(payload.advertId(), cabinet.getId());
            return WbApiEventExecutionResult.completedSuccessfully();
        } catch (WbApiUnauthorizedScopeException e) {
            if (WbPromotionCampaignControlWriteService.isReadOnlyTokenError(e)) {
                promotionControlWriteService.recordReadOnlyTokenBlock(cabinet.getId());
                return WbApiEventExecutionResult.finalError(WbPromotionCampaignControlWriteService.READ_ONLY_USER_MESSAGE);
            }
            return WbApiEventExecutionResult.finalError(e.getMessage());
        } catch (WbRateLimitDeferException e) {
            return WbEventExecutionErrors.fromDeferException(e);
        } catch (org.springframework.web.client.RestClientException e) {
            WbApiEventExecutionResult deferResult = WbEventExecutionErrors.deferResultIfPresent(e);
            if (deferResult != null) {
                return deferResult;
            }
            if (WbPromotionCampaignControlWriteService.isReadOnlyTokenError(e)) {
                promotionControlWriteService.recordReadOnlyTokenBlock(cabinet.getId());
                return WbApiEventExecutionResult.finalError(WbPromotionCampaignControlWriteService.READ_ONLY_USER_MESSAGE);
            }
            if (e.getMessage() != null && !e.getMessage().contains("429")) {
                if (WbCampaignStartBudgetGuard.isNoBudgetToStartError(e.getMessage())) {
                    startBudgetGuard.blockStartDueToNoBudget(payload.advertId(), cabinet.getId());
                    return WbApiEventExecutionResult.skippedNoBudget(WbCampaignStartBudgetGuard.NO_BUDGET_USER_MESSAGE);
                }
                return WbApiEventExecutionResult.finalError(e.getMessage());
            }
            return WbEventExecutionErrors.wrapRestClientException(e);
        } catch (Exception e) {
            if (WbCampaignStartBudgetGuard.isNoBudgetToStartError(e.getMessage())) {
                startBudgetGuard.blockStartDueToNoBudget(payload.advertId(), cabinet.getId());
                return WbApiEventExecutionResult.skippedNoBudget(WbCampaignStartBudgetGuard.NO_BUDGET_USER_MESSAGE);
            }
            return WbEventExecutionErrors.wrapDeferOrRetryable(e);
        }
    }
}
