package ru.oparin.solution.service.retention;

/**
 * Задача очистки одной таблицы (или набора связанных данных) по сроку хранения.
 * Новые таблицы подключаются новой реализацией-бином Spring.
 */
public interface RetentionCleanupTask {

    /**
     * Стабильный код задачи для логов и метрик.
     */
    String code();

    /**
     * Имя таблицы в схеме {@code solution}.
     */
    String tableName();

    /**
     * Краткое описание данных для логов.
     */
    String description();

    /**
     * Удаляет устаревшие строки.
     *
     * @return итог прогона (число строк, cutoff, длительность)
     */
    RetentionCleanupResult cleanup();
}
