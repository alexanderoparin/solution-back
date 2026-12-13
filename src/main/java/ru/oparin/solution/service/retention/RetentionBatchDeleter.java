package ru.oparin.solution.service.retention;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.IntSupplier;

/**
 * Выполняет удаление устаревших строк пачками в отдельных коротких транзакциях.
 */
@Component
@RequiredArgsConstructor
public class RetentionBatchDeleter {

    /**
     * Размер одной пачки DELETE: баланс между длиной блокировки и числом round-trip.
     */
    public static final int DEFAULT_BATCH_SIZE = 10_000;

    private final PlatformTransactionManager transactionManager;

    /**
     * Удаляет, пока очередная пачка не станет меньше {@code batchSize}.
     *
     * @param batchDelete поставщик: один DELETE ... LIMIT batchSize, возвращает число удалённых
     * @param batchSize   размер пачки
     * @return суммарно удалённые строки и число пачек
     */
    public BatchTotals deleteInBatches(IntSupplier batchDelete, int batchSize) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionTemplate.PROPAGATION_REQUIRES_NEW);

        long deleted = 0;
        int batches = 0;
        int removed;
        do {
            Integer batchRemoved = template.execute(status -> batchDelete.getAsInt());
            removed = batchRemoved == null ? 0 : batchRemoved;
            if (removed > 0) {
                deleted += removed;
                batches++;
            }
        } while (removed >= batchSize);
        return new BatchTotals(deleted, batches);
    }

    /**
     * Сводка по пачечному удалению.
     *
     * @param deletedRows суммарно удалено
     * @param batches     число непустых пачек
     */
    public record BatchTotals(long deletedRows, int batches) {
    }
}
