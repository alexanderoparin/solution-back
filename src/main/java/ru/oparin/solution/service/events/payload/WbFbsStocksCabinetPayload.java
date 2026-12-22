package ru.oparin.solution.service.events.payload;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Builder;

/**
 * Остатки FBS одного склада продавца.
 * {@code warehouseId == null} — устаревшее событие на весь кабинет: исполнитель ставит события по складам.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Builder
public record WbFbsStocksCabinetPayload(
        Long warehouseId
) {
}
