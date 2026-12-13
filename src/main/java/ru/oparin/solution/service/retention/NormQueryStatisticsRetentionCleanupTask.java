package ru.oparin.solution.service.retention;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.oparin.solution.repository.WbPromotionNormQueryStatisticsRepository;

import java.time.LocalDate;
import java.time.ZoneId;

/**
 * Очистка дневной статистики по поисковым кластерам РК WB ({@code wb_promotion_norm_query_statistics}).
 * Храним 2 месяца по полю {@code date}.
 */
@Component
@RequiredArgsConstructor
public class NormQueryStatisticsRetentionCleanupTask implements RetentionCleanupTask {

    private static final ZoneId ZONE = ZoneId.of("Europe/Moscow");
    private static final int RETENTION_MONTHS = 2;

    private final WbPromotionNormQueryStatisticsRepository repository;
    private final RetentionBatchDeleter batchDeleter;

    @Override
    public String code() {
        return "wb_norm_query_statistics";
    }

    @Override
    public String tableName() {
        return "wb_promotion_norm_query_statistics";
    }

    @Override
    public String description() {
        return "Дневная статистика по поисковым кластерам РК WB";
    }

    @Override
    public RetentionCleanupResult cleanup() {
        LocalDate cutoff = LocalDate.now(ZONE).minusMonths(RETENTION_MONTHS);
        long startedAtMs = System.currentTimeMillis();
        RetentionBatchDeleter.BatchTotals totals = batchDeleter.deleteInBatches(
                () -> repository.deleteBatchByDateBefore(cutoff, RetentionBatchDeleter.DEFAULT_BATCH_SIZE),
                RetentionBatchDeleter.DEFAULT_BATCH_SIZE
        );
        return new RetentionCleanupResult(
                code(),
                tableName(),
                description(),
                "date < " + cutoff + " (retention " + RETENTION_MONTHS + " мес.)",
                totals.deletedRows(),
                totals.batches(),
                System.currentTimeMillis() - startedAtMs
        );
    }
}
