package ru.oparin.solution.service.events;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.client.HttpClientErrorException;
import ru.oparin.solution.exception.OzonRateLimitDeferException;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.CabinetUpdateErrorScope;
import ru.oparin.solution.model.OzonApiEvent;
import ru.oparin.solution.service.CabinetScopeStatusService;
import ru.oparin.solution.service.CabinetService;
import ru.oparin.solution.service.CabinetUpdateErrorService;
import ru.oparin.solution.service.OzonSellerSubscriptionService;
import ru.oparin.solution.service.events.payload.OzonAnalyticsDataCabinetPayload;
import ru.oparin.solution.service.ozon.OzonApiCategory;
import ru.oparin.solution.service.ozon.OzonEndpointRateLimitCoordinator;
import ru.oparin.solution.service.sync.OzonProductAnalyticsSyncService;
import ru.oparin.solution.service.sync.OzonProductAnalyticsSyncService.AnalyticsPageResult;

import java.time.LocalDate;
import java.time.LocalDateTime;

/**
 * Одна страница аналитики продаж Ozon. Следующая страница ставится отдельным событием
 * с паузой лимита {@code /v1/analytics/data}.
 */
@Component("ozonAnalyticsDataCabinetEventExecutor")
@RequiredArgsConstructor
@Slf4j
public class OzonAnalyticsDataCabinetEventExecutor implements OzonApiEventExecutor {

    private final OzonApiEventService eventService;
    private final CabinetService cabinetService;
    private final OzonProductAnalyticsSyncService analyticsSyncService;
    private final CabinetUpdateErrorService cabinetUpdateErrorService;
    private final CabinetScopeStatusService cabinetScopeStatusService;
    private final OzonSellerSubscriptionService ozonSellerSubscriptionService;
    private final OzonEndpointRateLimitCoordinator rateLimitCoordinator;

    @Override
    public OzonApiEventExecutionResult execute(OzonApiEvent event) {
        OzonAnalyticsDataCabinetPayload payload = eventService.readPayload(event, OzonAnalyticsDataCabinetPayload.class);
        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(event.getCabinet().getId());
        String clientId = cabinet.getOzonClientId();
        String apiKey = cabinet.getApiKey();
        if (clientId == null || clientId.isBlank() || apiKey == null || apiKey.isBlank()) {
            return OzonApiEventExecutionResult.finalError("У Ozon-кабинета не заданы Client-Id или Api-Key");
        }

        LocalDate dateTo = payload != null && payload.dateTo() != null
                ? payload.dateTo()
                : LocalDate.now().minusDays(1);
        LocalDate dateFrom = payload != null && payload.dateFrom() != null
                ? payload.dateFrom()
                : dateTo.minusDays(13);
        int offset = payload != null ? payload.resolvedOffset() : 0;

        try {
            if (offset == 0) {
                try {
                    ozonSellerSubscriptionService.refreshSellerInfoFromApi(cabinet);
                } catch (Exception e) {
                    log.warn("Ozon subscription refresh failed for cabinetId={}: {}", cabinet.getId(), e.getMessage());
                }
            }
            AnalyticsPageResult pageResult = analyticsSyncService.syncAnalyticsPage(
                    cabinet, clientId, apiKey, dateFrom, dateTo, offset);
            if (pageResult.hasMore()) {
                long delaySeconds = Math.max(1L, rateLimitCoordinator.getAnalyticsSpacingMs() / 1_000L);
                eventService.enqueueAnalyticsDataPageEvent(
                        cabinet.getId(),
                        dateFrom,
                        dateTo,
                        pageResult.nextOffset(),
                        event.getTriggerSource(),
                        LocalDateTime.now().plusSeconds(delaySeconds)
                );
                log.info("Ozon analytics страница загружена, следующая offset={} cabinetId={}",
                        pageResult.nextOffset(), cabinet.getId());
                return OzonApiEventExecutionResult.completedSuccessfully();
            }
            cabinetScopeStatusService.recordSuccess(cabinet.getId(), OzonApiCategory.ANALYTICS);
            eventService.markMainCompleted(cabinet.getId());
            log.info("Ozon analytics загружена, main завершён для cabinetId={}, период={}..{}",
                    cabinet.getId(), dateFrom, dateTo);
            return OzonApiEventExecutionResult.completedSuccessfully();
        } catch (OzonRateLimitDeferException e) {
            return deferredWithoutAttempt(e.getMessage(), e.getDeferUntil());
        } catch (HttpClientErrorException e) {
            if (e.getStatusCode().value() == 429) {
                return OzonApiEventExecutionResult.deferredPoll(
                        "Rate limit Ozon API (analytics)",
                        rateLimitCoordinator.deferUntilAfter429(e.getResponseHeaders())
                );
            }
            if (e.getStatusCode().value() == 401 || e.getStatusCode().value() == 403) {
                cabinetScopeStatusService.recordFailure(cabinet.getId(), OzonApiCategory.ANALYTICS, e.getMessage());
            }
            cabinetUpdateErrorService.recordError(cabinet.getId(), CabinetUpdateErrorScope.MAIN, e.getMessage());
            return OzonApiEventExecutionResult.retryableError("Ozon API analytics: " + e.getStatusCode());
        } catch (Exception e) {
            OzonRateLimitDeferException defer = OzonRateLimitDeferException.findInChain(e);
            if (defer != null) {
                return deferredWithoutAttempt(defer.getMessage(), defer.getDeferUntil());
            }
            cabinetUpdateErrorService.recordError(cabinet.getId(), CabinetUpdateErrorScope.MAIN, e.getMessage());
            return OzonApiEventExecutionResult.retryableError(e.getMessage());
        }
    }

    private static OzonApiEventExecutionResult deferredWithoutAttempt(String message, LocalDateTime deferUntil) {
        return OzonApiEventExecutionResult.deferredPoll(
                message,
                deferUntil != null ? deferUntil : LocalDateTime.now().plusSeconds(60)
        );
    }
}
