package ru.oparin.solution.util;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * Стандартные периоды синхронизации данных WB.
 */
public final class WbSyncPeriods {

    /** Период синка воронки продаж через WB API (лимит API — 7 дней за запрос). */
    public static final int FUNNEL_DAYS = 7;

    /** Период прочих этапов полного обновления (item-rating, календарь акций и т.д.). */
    public static final int MAIN_SYNC_DAYS = 14;

    /** Период синка рекламной статистики (fullstats). */
    public static final int PROMOTION_DAYS = 28;

    /**
     * Максимум дней в одном запросе fullstats: короче окно — меньше строк на сохранение
     * и событие укладывается в таймаут очереди.
     */
    public static final int PROMOTION_STATS_REQUEST_DAYS = 7;

    private WbSyncPeriods() {
    }

    /**
     * Закрытый интервал дат.
     *
     * @param from начало включительно
     * @param to конец включительно
     */
    public record DateRange(LocalDate from, LocalDate to) {
    }

    /**
     * Начало периода воронки относительно {@code dateTo} (включительно).
     */
    public static LocalDate funnelFrom(LocalDate dateTo) {
        return dateTo.minusDays(FUNNEL_DAYS - 1L);
    }

    /**
     * Начало основного периода синка (не воронка/fullstats).
     */
    public static LocalDate mainSyncFrom(LocalDate dateTo) {
        return dateTo.minusDays(MAIN_SYNC_DAYS - 1L);
    }

    /**
     * Начало периода fullstats относительно {@code dateTo} (включительно).
     */
    public static LocalDate promotionFrom(LocalDate dateTo) {
        return dateTo.minusDays(PROMOTION_DAYS - 1L);
    }

    /**
     * Режет включительный период на куски не длиннее {@code maxDays}.
     *
     * @param from начало периода
     * @param to конец периода
     * @param maxDays максимальная длина куска в днях
     * @return куски по порядку; пустой список, если период некорректен
     */
    public static List<DateRange> splitInclusive(LocalDate from, LocalDate to, int maxDays) {
        if (from == null || to == null || from.isAfter(to) || maxDays <= 0) {
            return List.of();
        }
        List<DateRange> ranges = new ArrayList<>();
        LocalDate cursor = from;
        while (!cursor.isAfter(to)) {
            LocalDate chunkEnd = cursor.plusDays(maxDays - 1L);
            if (chunkEnd.isAfter(to)) {
                chunkEnd = to;
            }
            ranges.add(new DateRange(cursor, chunkEnd));
            cursor = chunkEnd.plusDays(1);
        }
        return ranges;
    }
}
