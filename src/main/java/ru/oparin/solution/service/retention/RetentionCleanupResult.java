package ru.oparin.solution.service.retention;

/**
 * Итог очистки одной таблицы по retention-политике.
 *
 * @param code         код задачи
 * @param tableName    имя таблицы
 * @param description  описание данных
 * @param cutoffLabel  граница удаления (для логов)
 * @param deletedRows  сколько строк удалено
 * @param batches      сколько пачек DELETE выполнено
 * @param durationMs   длительность в миллисекундах
 */
public record RetentionCleanupResult(
        String code,
        String tableName,
        String description,
        String cutoffLabel,
        long deletedRows,
        int batches,
        long durationMs
) {
}
