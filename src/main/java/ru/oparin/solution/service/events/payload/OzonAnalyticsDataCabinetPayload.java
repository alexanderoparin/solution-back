package ru.oparin.solution.service.events.payload;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Builder;

import java.time.LocalDate;

/**
 * Payload одной страницы аналитики продаж Ozon.
 * {@code offset == null} трактуется как первая страница.
 *
 * @param dateFrom начало периода
 * @param dateTo конец периода
 * @param offset смещение страницы {@code /v1/analytics/data}
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Builder
public record OzonAnalyticsDataCabinetPayload(
        LocalDate dateFrom,
        LocalDate dateTo,
        Integer offset
) {
    /**
     * Смещение текущей страницы: {@code null} считается нулём.
     *
     * @return offset не меньше нуля
     */
    public int resolvedOffset() {
        return offset == null || offset < 0 ? 0 : offset;
    }
}
