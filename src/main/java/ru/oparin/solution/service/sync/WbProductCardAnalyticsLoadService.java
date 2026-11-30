package ru.oparin.solution.service.sync;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.oparin.solution.dto.wb.WbSaleFunnelResponse;
import ru.oparin.solution.model.WbProductCard;
import ru.oparin.solution.model.WbProductCardAnalytics;
import ru.oparin.solution.repository.WbProductCardAnalyticsRepository;
import ru.oparin.solution.service.events.enqueue.WbAnalyticsFunnelEventEnqueue;
import ru.oparin.solution.service.wb.WbAnalyticsApiClient;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Загрузка и сохранение аналитики воронки продаж по карточкам товаров из WB API.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WbProductCardAnalyticsLoadService {

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private final WbProductCardAnalyticsRepository analyticsRepository;
    private final WbAnalyticsApiClient analyticsApiClient;

    /**
     * Загружает аналитику за период для всех карточек батчами по лимиту WB API.
     *
     * @return количество успешных загрузок и ошибок (по батчам)
     */
    public ProcessingResult loadAnalyticsForAllCards(
            List<WbProductCard> cards,
            String apiKey,
            LocalDate dateFrom,
            LocalDate dateTo
    ) {
        int successCount = 0;
        int errorCount = 0;
        int batchSize = WbAnalyticsFunnelEventEnqueue.MAX_NM_IDS_PER_REQUEST;

        for (int i = 0; i < cards.size(); i += batchSize) {
            int end = Math.min(i + batchSize, cards.size());
            List<WbProductCard> batch = cards.subList(i, end);
            try {
                loadAnalyticsForCards(batch, apiKey, dateFrom, dateTo);
                successCount += batch.size();
            } catch (Exception e) {
                log.error(
                        "Ошибка при загрузке аналитики для батча nmIds {}: {}",
                        batch.stream().map(WbProductCard::getNmId).toList(),
                        e.getMessage()
                );
                errorCount += batch.size();
            }
        }

        return new ProcessingResult(successCount, errorCount);
    }

    /**
     * Загружает аналитику для одной карточки.
     */
    public void loadAnalyticsForCard(WbProductCard card, String apiKey, LocalDate dateFrom, LocalDate dateTo) {
        loadAnalyticsForCards(List.of(card), apiKey, dateFrom, dateTo);
    }

    /**
     * Один запрос WB на батч карточек (не больше {@link WbAnalyticsFunnelEventEnqueue#MAX_NM_IDS_PER_REQUEST}).
     *
     * @param cards карточки одного кабинета
     * @param apiKey API-ключ
     * @param dateFrom начало периода
     * @param dateTo конец периода
     */
    public void loadAnalyticsForCards(
            List<WbProductCard> cards,
            String apiKey,
            LocalDate dateFrom,
            LocalDate dateTo
    ) {
        if (cards == null || cards.isEmpty()) {
            return;
        }
        if (cards.size() > WbAnalyticsFunnelEventEnqueue.MAX_NM_IDS_PER_REQUEST) {
            throw new IllegalArgumentException(
                    "Батч воронки: максимум "
                            + WbAnalyticsFunnelEventEnqueue.MAX_NM_IDS_PER_REQUEST
                            + " карточек, передано "
                            + cards.size()
            );
        }

        List<Long> nmIds = cards.stream().map(WbProductCard::getNmId).toList();
        WbSaleFunnelResponse analyticsResponse = fetchAnalytics(apiKey, nmIds, dateFrom, dateTo);
        if (analyticsResponse == null || analyticsResponse.getData() == null) {
            log.warn("Аналитика для батча nmIds {} не получена", nmIds);
            return;
        }

        Map<Long, WbProductCard> cardsByNmId = cards.stream()
                .collect(Collectors.toMap(WbProductCard::getNmId, Function.identity(), (a, b) -> a));
        saveAnalyticsData(cardsByNmId, analyticsResponse, dateFrom, dateTo);
    }

    private WbSaleFunnelResponse fetchAnalytics(
            String apiKey,
            List<Long> nmIds,
            LocalDate dateFrom,
            LocalDate dateTo
    ) {
        String dateFromStr = dateFrom.format(DATE_FORMATTER);
        String dateToStr = dateTo.format(DATE_FORMATTER);
        return analyticsApiClient.getSaleFunnelProducts(apiKey, nmIds, dateFromStr, dateToStr);
    }

    private void saveAnalyticsData(
            Map<Long, WbProductCard> cardsByNmId,
            WbSaleFunnelResponse analyticsResponse,
            LocalDate dateFrom,
            LocalDate dateTo
    ) {
        Map<Long, Integer> savedByNm = new HashMap<>();
        Map<Long, Integer> updatedByNm = new HashMap<>();
        List<AnalyticsSaveItem> itemsToSave = new ArrayList<>();

        for (WbSaleFunnelResponse.DailyData dailyData : analyticsResponse.getData()) {
            if (dailyData == null || dailyData.getDt() == null || dailyData.getNmId() == null) {
                continue;
            }
            WbProductCard card = cardsByNmId.get(dailyData.getNmId());
            if (card == null) {
                continue;
            }

            try {
                LocalDate date = LocalDate.parse(dailyData.getDt(), DATE_FORMATTER);
                if (!isDateInRange(date, dateFrom, dateTo)) {
                    continue;
                }
                itemsToSave.add(new AnalyticsSaveItem(card, dailyData, date));
            } catch (Exception e) {
                log.error(
                        "Ошибка при подготовке аналитики для карточки nmID {} за дату {}: {}",
                        dailyData.getNmId(),
                        dailyData.getDt(),
                        e.getMessage()
                );
            }
        }

        if (!itemsToSave.isEmpty()) {
            for (AnalyticsSaveItem item : itemsToSave) {
                try {
                    boolean isNew = saveOrUpdateAnalytics(item.card(), item.dailyData(), item.date());
                    Long nmId = item.card().getNmId();
                    if (isNew) {
                        savedByNm.merge(nmId, 1, Integer::sum);
                    } else {
                        updatedByNm.merge(nmId, 1, Integer::sum);
                    }
                } catch (Exception e) {
                    log.error(
                            "Ошибка при сохранении аналитики для карточки nmID {} за дату {}: {}",
                            item.card().getNmId(),
                            item.date(),
                            e.getMessage()
                    );
                }
            }
        }

        for (Long nmId : cardsByNmId.keySet()) {
            log.info(
                    "Аналитика для карточки nmID {}: создано {}, обновлено {}",
                    nmId,
                    savedByNm.getOrDefault(nmId, 0),
                    updatedByNm.getOrDefault(nmId, 0)
            );
        }
    }

    @Transactional
    protected boolean saveOrUpdateAnalytics(WbProductCard card, WbSaleFunnelResponse.DailyData dailyData, LocalDate date) {
        Long cabinetId = card.getCabinet() != null ? card.getCabinet().getId() : null;
        Optional<WbProductCardAnalytics> existing = cabinetId != null
                ? analyticsRepository.findByProductCardNmIdAndDateAndCabinet_Id(card.getNmId(), date, cabinetId)
                : analyticsRepository.findByProductCardNmIdAndDate(card.getNmId(), date);

        WbProductCardAnalytics analytics = existing.orElseGet(() -> {
            WbProductCardAnalytics newAnalytics = new WbProductCardAnalytics();
            newAnalytics.setProductCard(card);
            newAnalytics.setDate(date);
            if (card.getCabinet() != null) {
                newAnalytics.setCabinet(card.getCabinet());
            }
            return newAnalytics;
        });
        if (card.getCabinet() != null && analytics.getCabinet() == null) {
            analytics.setCabinet(card.getCabinet());
        }

        analytics.setOpenCard(dailyData.getOpenCardCount());
        analytics.setAddToCart(dailyData.getAddToCartCount());
        analytics.setOrders(dailyData.getOrdersCount());
        analytics.setOrdersSum(dailyData.getOrdersSumRub());
        analytics.setBuyouts(dailyData.getBuyoutsCount());
        analytics.setBuyoutsSum(dailyData.getBuyoutsSumRub());
        Integer buyouts = dailyData.getBuyoutsCount();
        if (buyouts == null || buyouts <= 0) {
            analytics.setBuyoutPercent(null);
        } else {
            analytics.setBuyoutPercent(dailyData.getBuyoutPercent());
        }
        analyticsRepository.save(analytics);

        return existing.isEmpty();
    }

    private boolean isDateInRange(LocalDate date, LocalDate dateFrom, LocalDate dateTo) {
        return !date.isBefore(dateFrom) && !date.isAfter(dateTo);
    }

    public record ProcessingResult(int successCount, int errorCount) {}

    private record AnalyticsSaveItem(WbProductCard card, WbSaleFunnelResponse.DailyData dailyData, LocalDate date) {}
}
