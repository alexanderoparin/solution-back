package ru.oparin.solution.service.events;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import ru.oparin.solution.exception.WbApiUnauthorizedScopeException;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.WbApiEvent;
import ru.oparin.solution.service.CabinetScopeStatusService;
import ru.oparin.solution.service.CabinetService;
import ru.oparin.solution.service.WbProductFbsStocksService;
import ru.oparin.solution.service.events.payload.WbFbsStocksCabinetPayload;
import ru.oparin.solution.service.wb.WbApiCategory;

/**
 * Синхронизация остатков FBS одного склада продавца.
 * Событие без {@code warehouseId} (старый payload на весь кабинет) раскладывается на события по складам.
 */
@Component("fbsStocksCabinetEventExecutor")
@RequiredArgsConstructor
@Slf4j
public class WbFbsStocksCabinetEventExecutor implements WbApiEventExecutor {

    private final WbApiEventService eventService;
    private final CabinetService cabinetService;
    private final WbProductFbsStocksService productFbsStocksService;
    private final CabinetScopeStatusService cabinetScopeStatusService;

    @Override
    public WbApiEventExecutionResult execute(WbApiEvent event) {
        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(event.getCabinet().getId());
        if (cabinet.getApiKey() == null || cabinet.getApiKey().isBlank()) {
            return WbApiEventExecutionResult.finalError("У кабинета отсутствует API ключ");
        }
        WbFbsStocksCabinetPayload payload = eventService.readPayload(event, WbFbsStocksCabinetPayload.class);
        if (payload == null || payload.warehouseId() == null) {
            eventService.enqueueFbsStocksCabinetEvent(cabinet.getId(), event.getTriggerSource());
            log.info("FBS_STOCKS_CABINET без warehouseId разложен по складам, cabinetId={}, eventId={}",
                    cabinet.getId(), event.getId());
            return WbApiEventExecutionResult.completedSuccessfully();
        }
        try {
            productFbsStocksService.syncWarehouse(cabinet.getApiKey(), cabinet, payload.warehouseId());
            cabinetScopeStatusService.recordSuccess(cabinet.getId(), WbApiCategory.MARKETPLACE);
            return WbApiEventExecutionResult.completedSuccessfully();
        } catch (WbApiUnauthorizedScopeException e) {
            cabinetScopeStatusService.recordFailure(cabinet.getId(), e.getCategory(), e.getMessage());
            log.warn("Не удалось обновить остатки FBS кабинета {}, нет доступа к категории WB API: {}",
                    cabinet.getId(), e.getCategory().getDisplayName());
            return WbApiEventExecutionResult.completedSuccessfully();
        } catch (Exception e) {
            return WbEventExecutionErrors.wrapDeferOrRetryable(e);
        }
    }
}
