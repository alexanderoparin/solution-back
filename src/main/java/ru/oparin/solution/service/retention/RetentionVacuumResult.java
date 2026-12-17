package ru.oparin.solution.service.retention;

/**
 * Итог {@code VACUUM FULL} по одной таблице retention.
 *
 * @param tableName     имя таблицы в схеме {@code solution}
 * @param sizeBeforeBytes размер до vacuum
 * @param sizeAfterBytes  размер после vacuum
 * @param durationMs      длительность
 * @param skipped         {@code true}, если пропущено (мало места / ошибка проверок)
 * @param skipReason      причина пропуска; {@code null}, если выполнен
 */
public record RetentionVacuumResult(
        String tableName,
        long sizeBeforeBytes,
        long sizeAfterBytes,
        long durationMs,
        boolean skipped,
        String skipReason
) {
}
