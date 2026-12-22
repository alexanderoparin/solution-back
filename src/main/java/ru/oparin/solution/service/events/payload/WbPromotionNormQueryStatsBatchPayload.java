package ru.oparin.solution.service.events.payload;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Builder;

import java.time.LocalDate;
import java.util.List;

/**
 * Полезная нагрузка события {@code PROMOTION_NORMQUERY_STATS_BATCH}:
 * один HTTP-запрос статистики поисковых кластеров.
 * {@code items == null} — устаревшее событие на весь батч кампаний: исполнитель
 * раскладывает его на события по чанкам пар advertId/nmId.
 *
 * @param campaignIds список advertId кампаний, к которым относятся пары
 * @param batchIndex порядковый номер события в рамках периода (для dedupKey)
 * @param dateFrom начало периода синхронизации
 * @param dateTo конец периода синхронизации
 * @param includeStocks признак из главного шага очереди (на логику normquery не влияет)
 * @param items пары advertId/nmId одного запроса к WB (не больше лимита items)
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@Builder
public record WbPromotionNormQueryStatsBatchPayload(
        List<Long> campaignIds,
        int batchIndex,
        LocalDate dateFrom,
        LocalDate dateTo,
        boolean includeStocks,
        List<WbPromotionNormQueryItemPayload> items
) {
}
