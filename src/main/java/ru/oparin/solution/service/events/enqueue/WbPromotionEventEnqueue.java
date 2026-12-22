package ru.oparin.solution.service.events.enqueue;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.CabinetTokenType;
import ru.oparin.solution.model.WbApiEvent;
import ru.oparin.solution.model.WbApiEventType;
import ru.oparin.solution.repository.WbApiEventRepository;
import ru.oparin.solution.service.events.WbApiEventExecutors;
import ru.oparin.solution.service.events.WbApiEventQueueService;
import ru.oparin.solution.service.events.WbApiEventWriter;
import ru.oparin.solution.service.events.payload.*;
import ru.oparin.solution.service.sync.WbPromotionCampaignSyncService;
import ru.oparin.solution.service.sync.WbPromotionCampaignSyncService.NormQueryPair;
import ru.oparin.solution.service.sync.WbPromotionCampaignSyncService.StatisticsSyncIdGroup;
import ru.oparin.solution.util.WbSyncPeriods;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;

/**
 * Волна рекламы WB: count → adverts → stats → normquery, плюс start/pause РК.
 */
@Service
@RequiredArgsConstructor
public class WbPromotionEventEnqueue {

    private static final int MAX_ATTEMPTS = 5;
    private static final int PRIORITY = 85;
    private static final int STATS_PRIORITY_ACTIVE = 87;
    private static final int STATS_PRIORITY_PAUSED = 86;
    private static final int STATS_PRIORITY_REST = 85;
    private static final int CONTROL_PRIORITY = 95;
    private static final ZoneId LIST_SYNC_ZONE = ZoneId.of("Europe/Moscow");

    private final WbApiEventWriter writer;
    private final WbApiEventRepository eventRepository;
    private final WbApiEventQueueService queueService;
    private final WbPromotionCampaignSyncService promotionCampaignSyncService;

    /**
     * Поставить в очередь запуск рекламной кампании.
     *
     * @return id созданного события или {@code null}, если задача уже в очереди
     */
    @Transactional
    public Long enqueueWbPromotionCampaignStart(Long cabinetId, Long advertId, String triggerSource) {
        return enqueueWbPromotionCampaignControl(
                cabinetId,
                advertId,
                WbApiEventType.PROMOTION_CAMPAIGN_START,
                WbApiEventExecutors.PROMOTION_CAMPAIGN_START,
                "PROMOTION_START",
                triggerSource
        );
    }

    /**
     * Поставить в очередь паузу рекламной кампании.
     *
     * @return id созданного события или {@code null}, если задача уже в очереди
     */
    @Transactional
    public Long enqueueWbPromotionCampaignPause(Long cabinetId, Long advertId, String triggerSource) {
        return enqueueWbPromotionCampaignControl(
                cabinetId,
                advertId,
                WbApiEventType.PROMOTION_CAMPAIGN_PAUSE,
                WbApiEventExecutors.PROMOTION_CAMPAIGN_PAUSE,
                "PROMOTION_PAUSE",
                triggerSource
        );
    }

    /**
     * @return {@code true}, если создано новое событие PROMOTION_COUNT
     */
    @Transactional
    public boolean enqueuePromotionRequestLevelEvents(Long cabinetId, WbMainStepPayload payload, String triggerSource) {
        String dedupKey = payload.isCampaignsListOnly()
                ? "PROMOTION_COUNT_LIST:" + cabinetId
                : "PROMOTION_COUNT:" + promotionPeriodKey(cabinetId, payload.dateFrom(), payload.dateTo());
        return writer.insertIfAbsent(
                cabinetId,
                WbApiEventType.PROMOTION_COUNT,
                WbApiEventExecutors.PROMOTION_COUNT,
                payload,
                dedupKey,
                MAX_ATTEMPTS,
                PRIORITY,
                triggerSource,
                null
        ).isPresent();
    }

    /**
     * Sync только списка РК (count + adverts, без fullstats).
     * Dedup: один активный COUNT на кабинет; следующий слот (:20/:50) ставится после SUCCESS.
     *
     * @param cabinetId идентификатор кабинета
     * @param triggerSource источник (например SCHEDULED_CAMPAIGNS_LIST)
     * @return {@code true}, если событие создано
     */
    @Transactional
    public boolean enqueueCampaignsListSync(Long cabinetId, String triggerSource) {
        LocalDate today = LocalDate.now(LIST_SYNC_ZONE);
        WbMainStepPayload payload = WbMainStepPayload.builder()
                .dateFrom(today)
                .dateTo(today)
                .includeStocks(false)
                .campaignsListOnly(true)
                .build();
        return enqueuePromotionRequestLevelEvents(cabinetId, payload, triggerSource);
    }

    /**
     * Батчи advert_id для загрузки карточек РК.
     */
    @Transactional
    public void enqueuePromotionAdvertsBatchEvents(
            Long cabinetId,
            WbMainStepPayload payload,
            List<Long> campaignIds,
            String triggerSource
    ) {
        Cabinet cabinet = writer.requireCabinetWithTokenOverlay(cabinetId);
        int size = promotionCampaignSyncService.getCampaignsBatchSize(
                CabinetTokenType.effective(cabinet.getTokenType()));
        for (int i = 0, batchIndex = 0; i < campaignIds.size(); i += size, batchIndex++) {
            int end = Math.min(i + size, campaignIds.size());
            List<Long> batch = campaignIds.subList(i, end);
            enqueuePromotionAdvertsBatchEvent(cabinet, batch, batchIndex, payload, triggerSource);
        }
    }

    /**
     * После завершения advert-батчей ставит fullstats, если нет активных advert-батчей.
     */
    @Transactional
    public void schedulePromotionStatsAfterAdvertsIfReady(
            Long cabinetId,
            WbMainStepPayload payload,
            String triggerSource,
            long excludeAdvertBatchEventId
    ) {
        String advertsPrefix = promotionAdvertsDedupPrefix(cabinetId, payload.dateFrom(), payload.dateTo());
        if (eventRepository.existsOtherByCabinet_IdAndEventTypeAndStatusInAndDedupKeyPrefix(
                cabinetId,
                WbApiEventType.PROMOTION_ADVERTS_BATCH,
                WbApiEventWriter.ACTIVE_STATUSES,
                advertsPrefix,
                excludeAdvertBatchEventId
        )) {
            return;
        }
        List<StatisticsSyncIdGroup> groups = promotionCampaignSyncService.listCampaignIdGroupsForStatisticsSync(
                cabinetId);
        if (groups.isEmpty()) {
            queueService.tryFinalizeMain(cabinetId, excludeAdvertBatchEventId);
            return;
        }
        String statsPrefix = promotionStatsDedupPrefix(cabinetId, payload.dateFrom(), payload.dateTo());
        if (eventRepository.existsByCabinet_IdAndEventTypeAndStatusInAndDedupKeyPrefix(
                cabinetId,
                WbApiEventType.PROMOTION_STATS_BATCH,
                WbApiEventWriter.ACTIVE_STATUSES,
                statsPrefix
        )) {
            return;
        }
        Cabinet cabinet = writer.requireCabinetWithTokenOverlay(cabinetId);
        int statBatchSize = promotionCampaignSyncService.getStatisticsBatchSize(
                CabinetTokenType.effective(cabinet.getTokenType()));
        List<WbSyncPeriods.DateRange> dateChunks = WbSyncPeriods.splitInclusive(
                payload.dateFrom(), payload.dateTo(), WbSyncPeriods.PROMOTION_STATS_REQUEST_DAYS);
        int batchIndex = 0;
        for (StatisticsSyncIdGroup group : groups) {
            int priority = statsBatchPriority(group.rank());
            for (List<Long> batch : chunk(group.advertIds(), statBatchSize)) {
                for (WbSyncPeriods.DateRange dateChunk : dateChunks) {
                    enqueuePromotionStatsBatchEvent(
                            cabinet, batch, batchIndex, payload, dateChunk, triggerSource, priority);
                    batchIndex++;
                }
            }
        }
        if (batchIndex == 0) {
            queueService.tryFinalizeMain(cabinetId, excludeAdvertBatchEventId);
        }
    }

    /**
     * Раскладывает устаревшее событие fullstats без окна запроса на куски периода.
     *
     * @param cabinetId идентификатор кабинета
     * @param payload полезная нагрузка исходного события
     * @param triggerSource источник постановки
     * @param priority приоритет исходного события
     */
    @Transactional
    public void enqueuePromotionStatsDateChunks(
            Long cabinetId,
            WbPromotionStatsBatchPayload payload,
            String triggerSource,
            Integer priority
    ) {
        if (payload == null || payload.campaignIds() == null || payload.campaignIds().isEmpty()) {
            return;
        }
        Cabinet cabinet = writer.requireCabinetWithTokenOverlay(cabinetId);
        int eventPriority = priority != null ? priority : PRIORITY;
        WbMainStepPayload wave = WbMainStepPayload.builder()
                .dateFrom(payload.dateFrom())
                .dateTo(payload.dateTo())
                .includeStocks(payload.includeStocks())
                .build();
        List<WbSyncPeriods.DateRange> dateChunks = WbSyncPeriods.splitInclusive(
                payload.dateFrom(), payload.dateTo(), WbSyncPeriods.PROMOTION_STATS_REQUEST_DAYS);
        String dedupPrefix = promotionStatsDedupPrefix(cabinetId, payload.dateFrom(), payload.dateTo())
                + payload.batchIndex() + ":";
        for (WbSyncPeriods.DateRange dateChunk : dateChunks) {
            enqueuePromotionStatsBatchEvent(
                    cabinet,
                    payload.campaignIds(),
                    payload.batchIndex(),
                    wave,
                    dateChunk,
                    triggerSource,
                    eventPriority,
                    dedupPrefix + dateChunk.from() + ":" + dateChunk.to()
            );
        }
    }

    /**
     * Есть ли другие активные батчи fullstats за период.
     */
    @Transactional(readOnly = true)
    public boolean hasOtherActivePromotionStatsBatches(
            Long cabinetId,
            Long excludeEventId,
            LocalDate dateFrom,
            LocalDate dateTo
    ) {
        return eventRepository.existsOtherByCabinet_IdAndEventTypeAndStatusInAndDedupKeyPrefix(
                cabinetId,
                WbApiEventType.PROMOTION_STATS_BATCH,
                WbApiEventWriter.ACTIVE_STATUSES,
                promotionStatsDedupPrefix(cabinetId, dateFrom, dateTo),
                excludeEventId
        );
    }

    /**
     * После завершения всех батчей fullstats ставит в очередь загрузку normquery stats.
     */
    @Transactional
    public void schedulePromotionNormQueryStatsIfReady(
            Long cabinetId,
            LocalDate dateFrom,
            LocalDate dateTo,
            boolean includeStocks,
            String triggerSource,
            long excludeStatsBatchEventId
    ) {
        if (eventRepository.existsOtherByCabinet_IdAndEventTypeAndStatusInAndDedupKeyPrefix(
                cabinetId,
                WbApiEventType.PROMOTION_STATS_BATCH,
                WbApiEventWriter.ACTIVE_STATUSES,
                promotionStatsDedupPrefix(cabinetId, dateFrom, dateTo),
                excludeStatsBatchEventId
        )) {
            return;
        }
        List<StatisticsSyncIdGroup> groups = promotionCampaignSyncService.listCampaignIdGroupsForStatisticsSync(
                cabinetId);
        if (groups.isEmpty()) {
            queueService.tryFinalizeMain(cabinetId, excludeStatsBatchEventId);
            return;
        }
        String normqueryPrefix = promotionNormQueryStatsDedupPrefix(cabinetId, dateFrom, dateTo);
        if (eventRepository.existsByCabinet_IdAndEventTypeAndStatusInAndDedupKeyPrefix(
                cabinetId,
                WbApiEventType.PROMOTION_NORMQUERY_STATS_BATCH,
                WbApiEventWriter.ACTIVE_STATUSES,
                normqueryPrefix
        )) {
            return;
        }
        Cabinet cabinet = writer.requireCabinetWithTokenOverlay(cabinetId);
        int batchSize = promotionCampaignSyncService.getNormqueryCampaignsBatchSize(
                CabinetTokenType.effective(cabinet.getTokenType()));
        WbMainStepPayload payload = WbMainStepPayload.builder()
                .dateFrom(dateFrom)
                .dateTo(dateTo)
                .includeStocks(includeStocks)
                .build();
        int batchIndex = 0;
        for (StatisticsSyncIdGroup group : groups) {
            int priority = statsBatchPriority(group.rank());
            for (List<Long> batch : chunk(group.advertIds(), batchSize)) {
                for (List<NormQueryPair> pairs : promotionCampaignSyncService.listNormQueryPairChunks(batch)) {
                    enqueuePromotionNormQueryStatsBatchEvent(
                            cabinet, batch, batchIndex, payload, pairs, triggerSource, priority);
                    batchIndex++;
                }
            }
        }
        if (batchIndex == 0) {
            queueService.tryFinalizeMain(cabinetId, excludeStatsBatchEventId);
        }
    }

    /**
     * Раскладывает устаревшее событие normquery без списка пар на чанки одного HTTP-запроса.
     *
     * @param cabinetId идентификатор кабинета
     * @param payload полезная нагрузка исходного события
     * @param triggerSource источник постановки
     * @param priority приоритет исходного события
     */
    @Transactional
    public void enqueuePromotionNormQueryItemChunks(
            Long cabinetId,
            WbPromotionNormQueryStatsBatchPayload payload,
            String triggerSource,
            Integer priority
    ) {
        if (payload == null || payload.campaignIds() == null || payload.campaignIds().isEmpty()) {
            return;
        }
        Cabinet cabinet = writer.requireCabinetWithTokenOverlay(cabinetId);
        int eventPriority = priority != null ? priority : PRIORITY;
        WbMainStepPayload wave = WbMainStepPayload.builder()
                .dateFrom(payload.dateFrom())
                .dateTo(payload.dateTo())
                .includeStocks(payload.includeStocks())
                .build();
        String dedupPrefix = promotionNormQueryStatsDedupPrefix(cabinetId, payload.dateFrom(), payload.dateTo())
                + payload.batchIndex() + ":";
        int chunkIndex = 0;
        for (List<NormQueryPair> pairs : promotionCampaignSyncService.listNormQueryPairChunks(payload.campaignIds())) {
            enqueuePromotionNormQueryStatsBatchEvent(
                    cabinet,
                    payload.campaignIds(),
                    payload.batchIndex(),
                    wave,
                    pairs,
                    triggerSource,
                    eventPriority,
                    dedupPrefix + chunkIndex
            );
            chunkIndex++;
        }
    }

    /**
     * Есть ли другие активные батчи normquery stats за период.
     */
    @Transactional(readOnly = true)
    public boolean hasOtherActivePromotionNormQueryStatsBatches(
            Long cabinetId,
            Long excludeEventId,
            LocalDate dateFrom,
            LocalDate dateTo
    ) {
        return eventRepository.existsOtherByCabinet_IdAndEventTypeAndStatusInAndDedupKeyPrefix(
                cabinetId,
                WbApiEventType.PROMOTION_NORMQUERY_STATS_BATCH,
                WbApiEventWriter.ACTIVE_STATUSES,
                promotionNormQueryStatsDedupPrefix(cabinetId, dateFrom, dateTo),
                excludeEventId
        );
    }

    /**
     * Активный запуск РК в очереди.
     */
    @Transactional(readOnly = true)
    public boolean hasActiveWbPromotionCampaignStart(Long cabinetId, Long advertId) {
        return hasActivePromotionControl(cabinetId, advertId, "PROMOTION_START");
    }

    /**
     * Активная пауза РК в очереди.
     */
    @Transactional(readOnly = true)
    public boolean hasActiveWbPromotionCampaignPause(Long cabinetId, Long advertId) {
        return hasActivePromotionControl(cabinetId, advertId, "PROMOTION_PAUSE");
    }

    private Long enqueueWbPromotionCampaignControl(
            Long cabinetId,
            Long advertId,
            WbApiEventType eventType,
            String executorBean,
            String dedupPrefix,
            String triggerSource
    ) {
        String dedupKey = dedupPrefix + ":" + cabinetId + ":" + advertId;
        WbPromotionCampaignControlPayload payload = WbPromotionCampaignControlPayload.builder()
                .advertId(advertId)
                .build();
        return writer.insertIfAbsent(
                cabinetId,
                eventType,
                executorBean,
                payload,
                dedupKey,
                MAX_ATTEMPTS,
                CONTROL_PRIORITY,
                triggerSource,
                null
        ).map(WbApiEvent::getId).orElse(null);
    }

    private boolean hasActivePromotionControl(Long cabinetId, Long advertId, String dedupPrefix) {
        if (cabinetId == null || advertId == null) {
            return false;
        }
        return writer.existsActive(dedupPrefix + ":" + cabinetId + ":" + advertId);
    }

    private void enqueuePromotionAdvertsBatchEvent(
            Cabinet cabinet,
            List<Long> campaignIds,
            int batchIndex,
            WbMainStepPayload payload,
            String triggerSource
    ) {
        boolean listOnly = payload.isCampaignsListOnly();
        String dedupKey = listOnly
                ? "PROMOTION_ADVERTS_LIST:" + cabinet.getId() + ":" + batchIndex
                : promotionAdvertsDedupPrefix(cabinet.getId(), payload.dateFrom(), payload.dateTo()) + batchIndex;
        WbPromotionAdvertsBatchPayload batchPayload = WbPromotionAdvertsBatchPayload.builder()
                .campaignIds(campaignIds)
                .batchIndex(batchIndex)
                .dateFrom(payload.dateFrom())
                .dateTo(payload.dateTo())
                .includeStocks(payload.includeStocks())
                .campaignsListOnly(listOnly)
                .build();
        writer.insertIfAbsent(
                cabinet,
                WbApiEventType.PROMOTION_ADVERTS_BATCH,
                WbApiEventExecutors.PROMOTION_ADVERTS_BATCH,
                batchPayload,
                dedupKey,
                MAX_ATTEMPTS,
                PRIORITY,
                triggerSource,
                null
        );
    }

    private void enqueuePromotionStatsBatchEvent(
            Cabinet cabinet,
            List<Long> campaignIds,
            int batchIndex,
            WbMainStepPayload payload,
            WbSyncPeriods.DateRange dateChunk,
            String triggerSource,
            int priority
    ) {
        String dedupKey = promotionStatsDedupPrefix(cabinet.getId(), payload.dateFrom(), payload.dateTo()) + batchIndex;
        enqueuePromotionStatsBatchEvent(
                cabinet, campaignIds, batchIndex, payload, dateChunk, triggerSource, priority, dedupKey);
    }

    private void enqueuePromotionStatsBatchEvent(
            Cabinet cabinet,
            List<Long> campaignIds,
            int batchIndex,
            WbMainStepPayload payload,
            WbSyncPeriods.DateRange dateChunk,
            String triggerSource,
            int priority,
            String dedupKey
    ) {
        WbPromotionStatsBatchPayload batchPayload = WbPromotionStatsBatchPayload.builder()
                .campaignIds(campaignIds)
                .batchIndex(batchIndex)
                .dateFrom(payload.dateFrom())
                .dateTo(payload.dateTo())
                .includeStocks(payload.includeStocks())
                .requestDateFrom(dateChunk.from())
                .requestDateTo(dateChunk.to())
                .build();
        writer.insertIfAbsent(
                cabinet,
                WbApiEventType.PROMOTION_STATS_BATCH,
                WbApiEventExecutors.PROMOTION_STATS_BATCH,
                batchPayload,
                dedupKey,
                MAX_ATTEMPTS,
                priority,
                triggerSource,
                null
        );
    }

    private void enqueuePromotionNormQueryStatsBatchEvent(
            Cabinet cabinet,
            List<Long> campaignIds,
            int batchIndex,
            WbMainStepPayload payload,
            List<NormQueryPair> pairs,
            String triggerSource,
            int priority
    ) {
        String dedupKey = promotionNormQueryStatsDedupPrefix(cabinet.getId(), payload.dateFrom(), payload.dateTo())
                + batchIndex;
        enqueuePromotionNormQueryStatsBatchEvent(
                cabinet, campaignIds, batchIndex, payload, pairs, triggerSource, priority, dedupKey);
    }

    private void enqueuePromotionNormQueryStatsBatchEvent(
            Cabinet cabinet,
            List<Long> campaignIds,
            int batchIndex,
            WbMainStepPayload payload,
            List<NormQueryPair> pairs,
            String triggerSource,
            int priority,
            String dedupKey
    ) {
        WbPromotionNormQueryStatsBatchPayload batchPayload = WbPromotionNormQueryStatsBatchPayload.builder()
                .campaignIds(campaignIds)
                .batchIndex(batchIndex)
                .dateFrom(payload.dateFrom())
                .dateTo(payload.dateTo())
                .includeStocks(payload.includeStocks())
                .items(toNormQueryItemPayloads(pairs))
                .build();
        writer.insertIfAbsent(
                cabinet,
                WbApiEventType.PROMOTION_NORMQUERY_STATS_BATCH,
                WbApiEventExecutors.PROMOTION_NORMQUERY_STATS_BATCH,
                batchPayload,
                dedupKey,
                MAX_ATTEMPTS,
                priority,
                triggerSource,
                null
        );
    }

    private static List<WbPromotionNormQueryItemPayload> toNormQueryItemPayloads(List<NormQueryPair> pairs) {
        List<WbPromotionNormQueryItemPayload> items = new ArrayList<>();
        if (pairs == null) {
            return items;
        }
        for (NormQueryPair pair : pairs) {
            if (pair == null || pair.advertId() == null || pair.nmId() == null) {
                continue;
            }
            items.add(WbPromotionNormQueryItemPayload.builder()
                    .advertId(pair.advertId())
                    .nmId(pair.nmId())
                    .build());
        }
        return items;
    }

    /**
     * Приоритет батча статистики: активные выше паузы, пауза выше остальных.
     *
     * @param rank 0 — активна, 1 — пауза, 2 — остальные
     * @return приоритет события очереди
     */
    private static int statsBatchPriority(int rank) {
        if (rank == 0) {
            return STATS_PRIORITY_ACTIVE;
        }
        if (rank == 1) {
            return STATS_PRIORITY_PAUSED;
        }
        return STATS_PRIORITY_REST;
    }

    /**
     * Нарезает список ID на батчи заданного размера без выхода за границы списка.
     *
     * @param ids исходные идентификаторы одной группы статуса
     * @param size максимальный размер HTTP-батча
     * @return подсписки в исходном порядке
     */
    private static List<List<Long>> chunk(List<Long> ids, int size) {
        List<List<Long>> batches = new ArrayList<>();
        if (ids == null || ids.isEmpty() || size <= 0) {
            return batches;
        }
        for (int i = 0; i < ids.size(); i += size) {
            int end = Math.min(i + size, ids.size());
            batches.add(ids.subList(i, end));
        }
        return batches;
    }

    private static String promotionPeriodKey(Long cabinetId, LocalDate from, LocalDate to) {
        return cabinetId + ":" + from + ":" + to;
    }

    private static String promotionAdvertsDedupPrefix(Long cabinetId, LocalDate from, LocalDate to) {
        return "PROMOTION_ADVERTS_BATCH:" + promotionPeriodKey(cabinetId, from, to) + ":";
    }

    private static String promotionStatsDedupPrefix(Long cabinetId, LocalDate from, LocalDate to) {
        return "PROMOTION_STATS_BATCH:" + promotionPeriodKey(cabinetId, from, to) + ":";
    }

    private static String promotionNormQueryStatsDedupPrefix(Long cabinetId, LocalDate from, LocalDate to) {
        return "PROMOTION_NORMQUERY_STATS_BATCH:" + promotionPeriodKey(cabinetId, from, to) + ":";
    }
}
