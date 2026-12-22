package ru.oparin.solution.service.sync;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.oparin.solution.dto.ozon.OzonAnalyticsDataResponse;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.OzonProductCard;
import ru.oparin.solution.model.OzonProductCardAnalytics;
import ru.oparin.solution.repository.OzonProductCardAnalyticsRepository;
import ru.oparin.solution.repository.OzonProductCardRepository;
import ru.oparin.solution.service.OzonSellerSubscriptionService;
import ru.oparin.solution.service.ozon.OzonProductsApiClient;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Загрузка и сохранение аналитики продаж Ozon ({@code /v1/analytics/data}).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class OzonProductAnalyticsSyncService {

    private static final DateTimeFormatter DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd");
    private static final int PAGE_LIMIT = 1000;

    private static final List<String> BASIC_METRICS = List.of("ordered_units", "revenue");

    private final OzonProductsApiClient productsApiClient;
    private final OzonProductCardRepository productCardRepository;
    private final OzonProductCardAnalyticsRepository analyticsRepository;
    private final OzonSellerSubscriptionService ozonSellerSubscriptionService;

    /**
     * Загружает одну страницу аналитики за период и сохраняет в БД.
     *
     * @param cabinet кабинет
     * @param clientId Client-Id Ozon
     * @param apiKey ключ Seller API
     * @param dateFrom начало периода
     * @param dateTo конец периода
     * @param offset смещение страницы
     * @return признак следующей страницы и её offset
     */
    public AnalyticsPageResult syncAnalyticsPage(
            Cabinet cabinet,
            String clientId,
            String apiKey,
            LocalDate dateFrom,
            LocalDate dateTo,
            int offset
    ) {
        Map<Long, Long> productIdBySku = buildSkuToProductIdMap(cabinet.getId());
        if (productIdBySku.isEmpty()) {
            log.info("Ozon analytics: нет карточек со SKU для cabinetId={}, пропуск", cabinet.getId());
            ozonSellerSubscriptionService.updateFunnelAvailability(cabinet.getId(), false);
            return AnalyticsPageResult.completed();
        }

        MetricsLayout layout = MetricsLayout.basic();
        int safeOffset = Math.max(offset, 0);
        OzonAnalyticsDataResponse response = productsApiClient.getAnalyticsData(
                clientId,
                apiKey,
                dateFrom.format(DATE_FORMATTER),
                dateTo.format(DATE_FORMATTER),
                PAGE_LIMIT,
                safeOffset,
                layout.metricNames()
        );
        List<OzonAnalyticsDataResponse.Row> rows = response != null && response.getResult() != null
                ? response.getResult().getData()
                : null;
        if (rows == null || rows.isEmpty()) {
            log.info("Ozon analytics cabinetId={}: пустая страница offset={}, период={}..{}",
                    cabinet.getId(), safeOffset, dateFrom, dateTo);
            ozonSellerSubscriptionService.updateFunnelAvailability(cabinet.getId(), false);
            return AnalyticsPageResult.completed();
        }

        Set<Long> unknownSkus = new HashSet<>();
        SaveResult pageResult = saveRows(cabinet, rows, productIdBySku, dateFrom, dateTo, unknownSkus, layout);
        boolean hasMore = rows.size() >= PAGE_LIMIT;
        log.info("Ozon analytics cabinetId={}: offset={}, строк={}, сохранено/обновлено={}, "
                        + "пропущено без карточки={} (уник. SKU={}), hasMore={}, период={}..{}",
                cabinet.getId(), safeOffset, rows.size(), pageResult.saved(), pageResult.skippedUnknownSku(),
                unknownSkus.size(), hasMore, dateFrom, dateTo);
        if (!hasMore) {
            ozonSellerSubscriptionService.updateFunnelAvailability(cabinet.getId(), false);
            return AnalyticsPageResult.completed();
        }
        return new AnalyticsPageResult(true, safeOffset + PAGE_LIMIT);
    }

    /**
     * Результат одной страницы analytics/data.
     *
     * @param hasMore есть ли следующая страница
     * @param nextOffset offset следующей страницы
     */
    public record AnalyticsPageResult(boolean hasMore, int nextOffset) {
        /**
         * Последняя страница или пропуск без запроса следующих страниц.
         *
         * @return результат без продолжения
         */
        public static AnalyticsPageResult completed() {
            return new AnalyticsPageResult(false, 0);
        }
    }

    private Map<Long, Long> buildSkuToProductIdMap(Long cabinetId) {
        Map<Long, Long> map = new HashMap<>();
        for (OzonProductCard card : productCardRepository.findByCabinet_IdOrderByProductIdAsc(cabinetId)) {
            if (card.getSku() != null && card.getProductId() != null) {
                map.putIfAbsent(card.getSku(), card.getProductId());
            }
        }
        return map;
    }

    private SaveResult saveRows(
            Cabinet cabinet,
            List<OzonAnalyticsDataResponse.Row> rows,
            Map<Long, Long> productIdBySku,
            LocalDate dateFrom,
            LocalDate dateTo,
            Set<Long> unknownSkus,
            MetricsLayout layout
    ) {
        List<OzonProductCardAnalytics> toSave = new ArrayList<>();
        int skippedUnknownSku = 0;
        for (OzonAnalyticsDataResponse.Row row : rows) {
            ParsedRow parsed = parseRow(row, layout);
            if (parsed == null) {
                continue;
            }
            if (parsed.date().isBefore(dateFrom) || parsed.date().isAfter(dateTo)) {
                continue;
            }
            Long productId = productIdBySku.get(parsed.sku());
            if (productId == null) {
                unknownSkus.add(parsed.sku());
                skippedUnknownSku++;
                continue;
            }
            OzonProductCardAnalytics entity = analyticsRepository
                    .findByCabinet_IdAndProductIdAndDate(cabinet.getId(), productId, parsed.date())
                    .orElseGet(() -> OzonProductCardAnalytics.builder()
                            .cabinet(cabinet)
                            .productId(productId)
                            .date(parsed.date())
                            .build());
            entity.setSku(parsed.sku());
            entity.setOrderedUnits(parsed.orderedUnits());
            entity.setRevenue(parsed.revenue());
            if (layout.useExtendedMetrics()) {
                entity.setHitsViewPdp(parsed.hitsViewPdp());
                entity.setHitsTocart(parsed.hitsTocart());
                entity.setConvTocart(parsed.convTocart());
            } else {
                entity.setHitsViewPdp(null);
                entity.setHitsTocart(null);
                entity.setConvTocart(null);
            }
            toSave.add(entity);
        }
        if (!toSave.isEmpty()) {
            analyticsRepository.saveAll(toSave);
        }
        return new SaveResult(toSave.size(), skippedUnknownSku);
    }

    private static ParsedRow parseRow(OzonAnalyticsDataResponse.Row row, MetricsLayout layout) {
        if (row == null || row.getDimensions() == null || row.getDimensions().size() < 2) {
            return null;
        }
        Long sku = parseLong(row.getDimensions().get(0).getId());
        LocalDate date = parseDate(row.getDimensions().get(1).getId());
        if (sku == null || date == null) {
            return null;
        }
        List<Double> metrics = row.getMetrics();
        return new ParsedRow(
                sku,
                date,
                metricAsInt(metrics, layout.orderedUnitsIndex()),
                metricAsMoney(metrics, layout.revenueIndex()),
                null,
                null,
                null
        );
    }

    private static Long parseLong(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDate parseDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDate.parse(raw.trim(), DATE_FORMATTER);
        } catch (Exception e) {
            return null;
        }
    }

    private static BigDecimal metricAsMoney(List<Double> metrics, int index) {
        if (metrics == null || index >= metrics.size() || metrics.get(index) == null) {
            return null;
        }
        return BigDecimal.valueOf(metrics.get(index)).setScale(2, RoundingMode.HALF_UP);
    }

    private static Integer metricAsInt(List<Double> metrics, int index) {
        if (metrics == null || index >= metrics.size() || metrics.get(index) == null) {
            return null;
        }
        return (int) Math.round(metrics.get(index));
    }

    private static BigDecimal metricAsPercent(List<Double> metrics, int index) {
        if (metrics == null || index >= metrics.size() || metrics.get(index) == null) {
            return null;
        }
        return BigDecimal.valueOf(metrics.get(index)).setScale(4, RoundingMode.HALF_UP);
    }

    private record ParsedRow(
            Long sku,
            LocalDate date,
            Integer orderedUnits,
            BigDecimal revenue,
            Integer hitsViewPdp,
            Integer hitsTocart,
            BigDecimal convTocart
    ) {
    }

    private record SaveResult(int saved, int skippedUnknownSku) {
    }

    private record MetricsLayout(List<String> metricNames, boolean useExtendedMetrics) {
        static MetricsLayout basic() {
            return new MetricsLayout(BASIC_METRICS, false);
        }

        int orderedUnitsIndex() {
            return 0;
        }

        int revenueIndex() {
            return 1;
        }
    }
}
