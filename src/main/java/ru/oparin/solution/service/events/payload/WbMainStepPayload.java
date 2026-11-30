package ru.oparin.solution.service.events.payload;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Builder;

import java.time.LocalDate;

@JsonIgnoreProperties(ignoreUnknown = true)
@Builder
public record WbMainStepPayload(
        LocalDate dateFrom,
        LocalDate dateTo,
        boolean includeStocks,
        /**
         * Только список РК (count + adverts), без fullstats/normquery.
         */
        Boolean campaignsListOnly
) {
    /**
     * @return {@code true}, если нужен только список кампаний
     */
    public boolean isCampaignsListOnly() {
        return Boolean.TRUE.equals(campaignsListOnly);
    }
}
