package ru.oparin.solution.service.events.enqueue;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.oparin.solution.model.WbApiEventType;
import ru.oparin.solution.service.events.WbApiEventExecutors;
import ru.oparin.solution.service.events.WbApiEventWriter;
import ru.oparin.solution.service.events.payload.WbAnalyticsSalesFunnelPayload;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Постановка событий воронки продаж WB (батчи до {@link #MAX_NM_IDS_PER_REQUEST} nmId).
 */
@Service
@RequiredArgsConstructor
public class WbAnalyticsFunnelEventEnqueue {

    /**
     * Лимит WB API: {@code nmIds} в POST …/sales-funnel/products/history.
     */
    public static final int MAX_NM_IDS_PER_REQUEST = 20;

    private static final int MAX_ATTEMPTS = 5;
    private static final int PRIORITY = 90;

    private final WbApiEventWriter writer;

    /**
     * Воронка продаж одного артикула за период (совместимость).
     */
    @Transactional
    public void enqueueAnalyticsSalesFunnelEvent(
            Long cabinetId,
            Long nmId,
            LocalDate dateFrom,
            LocalDate dateTo,
            boolean includeStocks,
            String triggerSource
    ) {
        if (nmId == null) {
            return;
        }
        enqueueAnalyticsSalesFunnelEvents(
                cabinetId, List.of(nmId), dateFrom, dateTo, includeStocks, triggerSource);
    }

    /**
     * Воронка продаж: ставит события батчами по {@link #MAX_NM_IDS_PER_REQUEST} артикулов.
     *
     * @param cabinetId идентификатор кабинета
     * @param nmIds артикулы WB
     * @param dateFrom начало периода
     * @param dateTo конец периода
     * @param includeStocks флаг волны основного синка
     * @param triggerSource источник постановки
     */
    @Transactional
    public void enqueueAnalyticsSalesFunnelEvents(
            Long cabinetId,
            List<Long> nmIds,
            LocalDate dateFrom,
            LocalDate dateTo,
            boolean includeStocks,
            String triggerSource
    ) {
        if (nmIds == null || nmIds.isEmpty()) {
            return;
        }
        List<Long> distinct = nmIds.stream()
                .filter(Objects::nonNull)
                .distinct()
                .toList();
        if (distinct.isEmpty()) {
            return;
        }
        for (int i = 0, batchIndex = 0; i < distinct.size(); i += MAX_NM_IDS_PER_REQUEST, batchIndex++) {
            int end = Math.min(i + MAX_NM_IDS_PER_REQUEST, distinct.size());
            List<Long> batch = new ArrayList<>(distinct.subList(i, end));
            enqueueBatch(cabinetId, batch, batchIndex, dateFrom, dateTo, includeStocks, triggerSource);
        }
    }

    private void enqueueBatch(
            Long cabinetId,
            List<Long> batchNmIds,
            int batchIndex,
            LocalDate dateFrom,
            LocalDate dateTo,
            boolean includeStocks,
            String triggerSource
    ) {
        String dedupKey = "ANALYTICS_SALES_FUNNEL:"
                + cabinetId + ":" + dateFrom + ":" + dateTo + ":" + batchIndex;
        WbAnalyticsSalesFunnelPayload payload = WbAnalyticsSalesFunnelPayload.builder()
                .nmIds(batchNmIds)
                .dateFrom(dateFrom)
                .dateTo(dateTo)
                .includeStocks(includeStocks)
                .build();
        writer.insertIfAbsent(
                cabinetId,
                WbApiEventType.ANALYTICS_SALES_FUNNEL_NMID,
                WbApiEventExecutors.ANALYTICS,
                payload,
                dedupKey,
                MAX_ATTEMPTS,
                resolveBatchPriority(cabinetId, batchNmIds),
                triggerSource,
                null
        );
    }

    private int resolveBatchPriority(Long cabinetId, List<Long> batchNmIds) {
        int priority = PRIORITY;
        for (Long nmId : batchNmIds) {
            priority = Math.max(priority, writer.resolveNmIdEventPriority(cabinetId, nmId, PRIORITY));
        }
        return priority;
    }
}
