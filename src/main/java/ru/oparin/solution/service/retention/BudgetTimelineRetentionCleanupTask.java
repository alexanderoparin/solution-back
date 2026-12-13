package ru.oparin.solution.service.retention;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import ru.oparin.solution.repository.WbCampaignBudgetTimelineRepository;

import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * Очистка истории бюджета РК для графика ({@code wb_campaign_budget_timeline}).
 * Храним 1 месяц по полю {@code recorded_at}.
 */
@Component
@RequiredArgsConstructor
public class BudgetTimelineRetentionCleanupTask implements RetentionCleanupTask {

    private static final ZoneId ZONE = ZoneId.of("Europe/Moscow");
    private static final int RETENTION_MONTHS = 1;

    private final WbCampaignBudgetTimelineRepository repository;
    private final RetentionBatchDeleter batchDeleter;

    @Override
    public String code() {
        return "wb_campaign_budget_timeline";
    }

    @Override
    public String tableName() {
        return "wb_campaign_budget_timeline";
    }

    @Override
    public String description() {
        return "История бюджета РК для графика";
    }

    @Override
    public RetentionCleanupResult cleanup() {
        LocalDateTime cutoff = LocalDateTime.now(ZONE).minusMonths(RETENTION_MONTHS);
        long startedAtMs = System.currentTimeMillis();
        RetentionBatchDeleter.BatchTotals totals = batchDeleter.deleteInBatches(
                () -> repository.deleteBatchByRecordedAtBefore(cutoff, RetentionBatchDeleter.DEFAULT_BATCH_SIZE),
                RetentionBatchDeleter.DEFAULT_BATCH_SIZE
        );
        return new RetentionCleanupResult(
                code(),
                tableName(),
                description(),
                "recorded_at < " + cutoff + " (retention " + RETENTION_MONTHS + " мес.)",
                totals.deletedRows(),
                totals.batches(),
                System.currentTimeMillis() - startedAtMs
        );
    }
}
