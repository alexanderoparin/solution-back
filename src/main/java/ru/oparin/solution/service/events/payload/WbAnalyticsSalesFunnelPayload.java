package ru.oparin.solution.service.events.payload;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Builder;

import java.time.LocalDate;
import java.util.List;

/**
 * Payload воронки продаж WB: один {@code nmId} (legacy) или батч {@code nmIds} (до 20).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Builder
public record WbAnalyticsSalesFunnelPayload(
        /**
         * Один артикул (старые события в очереди).
         */
        Long nmId,
        /**
         * Батч артикулов (предпочтительно), 1…20.
         */
        List<Long> nmIds,
        LocalDate dateFrom,
        LocalDate dateTo,
        boolean includeStocks
) {
    /**
     * Артикулы для выполнения: {@code nmIds}, иначе одиночный {@code nmId}.
     */
    public List<Long> resolvedNmIds() {
        if (nmIds != null && !nmIds.isEmpty()) {
            return nmIds;
        }
        if (nmId != null) {
            return List.of(nmId);
        }
        return List.of();
    }
}
