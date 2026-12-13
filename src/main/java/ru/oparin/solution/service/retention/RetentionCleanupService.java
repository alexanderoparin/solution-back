package ru.oparin.solution.service.retention;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;

/**
 * Запускает все зарегистрированные {@link RetentionCleanupTask}.
 * Список задач расширяется новыми Spring-бинами.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RetentionCleanupService {

    private final List<RetentionCleanupTask> tasks;

    /**
     * Прогон всех retention-задач с подробным логом по каждой таблице и итогом.
     *
     * @return результаты по задачам (в порядке бинов)
     */
    public List<RetentionCleanupResult> cleanupAll() {
        List<RetentionCleanupTask> ordered = tasks == null ? List.of() : List.copyOf(tasks);
        if (ordered.isEmpty()) {
            log.warn("Retention cleanup: нет зарегистрированных задач очистки");
            return List.of();
        }

        log.info("Retention cleanup: старт, задач={}", ordered.size());
        long startedAtMs = System.currentTimeMillis();
        List<RetentionCleanupResult> results = new ArrayList<>(ordered.size());
        long totalDeleted = 0;

        for (RetentionCleanupTask task : ordered) {
            try {
                RetentionCleanupResult result = task.cleanup();
                results.add(result);
                totalDeleted += result.deletedRows();
                log.info(
                        "Retention cleanup: table={}, code={}, cutoff={}, deleted={}, batches={}, durationMs={}, desc={}",
                        result.tableName(),
                        result.code(),
                        result.cutoffLabel(),
                        result.deletedRows(),
                        result.batches(),
                        result.durationMs(),
                        result.description()
                );
            } catch (Exception e) {
                log.error(
                        "Retention cleanup: ошибка table={}, code={}, desc={}: {}",
                        task.tableName(),
                        task.code(),
                        task.description(),
                        e.getMessage(),
                        e
                );
            }
        }

        log.info(
                "Retention cleanup: завершено, задач={}, удаленоСтрокВсего={}, durationMs={}",
                results.size(),
                totalDeleted,
                System.currentTimeMillis() - startedAtMs
        );
        return results;
    }
}
