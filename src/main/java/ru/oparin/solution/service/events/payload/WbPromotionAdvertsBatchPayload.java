package ru.oparin.solution.service.events.payload;

import lombok.Builder;

import java.time.LocalDate;
import java.util.List;

@Builder
public record WbPromotionAdvertsBatchPayload(
        List<Long> campaignIds,
        int batchIndex,
        LocalDate dateFrom,
        LocalDate dateTo,
        boolean includeStocks,
        /**
         * Только список РК — после батча не ставить fullstats.
         */
        Boolean campaignsListOnly
) {
    /**
     * @return {@code true}, если после батча не нужна статистика
     */
    public boolean isCampaignsListOnly() {
        return Boolean.TRUE.equals(campaignsListOnly);
    }
}
