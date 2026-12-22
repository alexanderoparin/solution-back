package ru.oparin.solution.service.events.payload;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Builder;

import java.time.LocalDate;
import java.util.List;

/**
 * Полезная нагрузка события {@code PROMOTION_STATS_BATCH}: один запрос fullstats.
 * {@code dateFrom}/{@code dateTo} — период волны; {@code requestDateFrom}/{@code requestDateTo} —
 * окно HTTP-запроса. Без окна исполнитель раскладывает период на куски по
 * {@link ru.oparin.solution.util.WbSyncPeriods#PROMOTION_STATS_REQUEST_DAYS}.
 *
 * @param campaignIds список advertId кампаний в батче
 * @param batchIndex порядковый номер события в рамках периода (для dedupKey)
 * @param dateFrom начало периода волны синхронизации
 * @param dateTo конец периода волны синхронизации
 * @param includeStocks признак из главного шага очереди
 * @param requestDateFrom начало окна запроса fullstats
 * @param requestDateTo конец окна запроса fullstats
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Builder
public record WbPromotionStatsBatchPayload(
        List<Long> campaignIds,
        int batchIndex,
        LocalDate dateFrom,
        LocalDate dateTo,
        boolean includeStocks,
        LocalDate requestDateFrom,
        LocalDate requestDateTo
) {
}
