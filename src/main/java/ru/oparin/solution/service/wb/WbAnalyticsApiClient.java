package ru.oparin.solution.service.wb;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import ru.oparin.solution.dto.wb.*;
import ru.oparin.solution.model.CabinetTokenType;
import ru.oparin.solution.model.WbApiEventType;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;

/**
 * Клиент для работы с Analytics API Wildberries.
 * Эндпоинты: аналитика воронки продаж.
 * Категория WB API: Аналитика.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class WbAnalyticsApiClient extends AbstractWbApiClient {

    @Override
    protected WbApiCategory getApiCategory() {
        return WbApiCategory.ANALYTICS;
    }

    private static final int MAX_ANALYTICS_PERIOD_DAYS = 7;
    private static final int ITEM_RATING_PAGE_LIMIT = 1000;

    @Value("${wb.retries.max-429-basic}")
    private int maxRetries429Basic;
    @Value("${wb.retries.max-429-personal}")
    private int maxRetries429Personal;

    private final WbApiTokenTypeResolver tokenTypeResolver;

    /**
     * Отчёт «Оценка товара» — одна страница (POST /api/analytics/v2/item-rating).
     * Период: последние 30 дней до вчера — иначе за один день WB часто отдаёт {@code feedbackRating=0}.
     *
     * @param apiKey API-ключ (категория «Аналитика»)
     * @param offset смещение пагинации
     * @return ответ с data.items
     */
    public WbItemRatingResponse postItemRating(String apiKey, int offset) {
        String fullUrl = WbApiEventType.ANALYTICS_ITEM_RATING_CABINET.getDefaultUrl();
        logWbApiCall(fullUrl, "оценка товара item-rating", null);

        LocalDate yesterday = LocalDate.now().minusDays(1);
        LocalDate periodStart = yesterday.minusDays(29);
        DateTimeFormatter isoDate = DateTimeFormatter.ISO_LOCAL_DATE;
        WbItemRatingRequest request = WbItemRatingRequest.builder()
                .currentPeriod(WbItemRatingRequest.Period.builder()
                        .start(periodStart.format(isoDate))
                        .end(yesterday.format(isoDate))
                        .build())
                .orderBy(WbItemRatingRequest.OrderBy.builder().field("feedbackRating").mode("desc").build())
                .limit(ITEM_RATING_PAGE_LIMIT)
                .offset(offset)
                .build();

        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        int maxRetries429 = tokenType == CabinetTokenType.PERSONAL ? maxRetries429Personal : maxRetries429Basic;
        long retryDelayMs429 = WbApiEventType.ANALYTICS_ITEM_RATING_CABINET.getRequestDelayMs(tokenType);

        try {
            ResponseEntity<String> response = executeWithConnectionRetry(
                    "оценка товара WB item-rating offset=" + offset,
                    () -> executeWithRetry(
                            fullUrl,
                            apiKey,
                            request,
                            maxRetries429,
                            retryDelayMs429,
                            "оценка товара item-rating"
                    )
            );
            return objectMapper.readValue(response.getBody(), WbItemRatingResponse.class);
        } catch (HttpClientErrorException e) {
            throwIf401ScopeNotAllowed(e);
            logWbApiError("оценка товара WB item-rating offset=" + offset, e);
            throw new RestClientException("Ошибка при получении отчёта item-rating: " + e.getMessage(), e);
        } catch (RestClientException e) {
            throw e;
        } catch (Exception e) {
            log.error("Ошибка при парсинге ответа item-rating offset={}: {}", offset, e.getMessage());
            throw new RestClientException("Ошибка при парсинге ответа item-rating: " + e.getMessage(), e);
        }
    }

    /**
     * Пауза между страницами item-rating в legacy-синхронизации (один поток).
     */
    public void delayBetweenWbItemRatingRequests(String apiKey) {
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        long ms = Math.max(1L, WbApiEventType.ANALYTICS_ITEM_RATING_CABINET.getRequestDelayMs(tokenType));
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Прервана пауза между запросами item-rating WB", e);
        }
    }

    /**
     * Получение аналитики воронки продаж по одной карточке.
     */
    public WbSaleFunnelResponse getSaleFunnelProduct(String apiKey, Long nmId, String dateFrom, String dateTo) {
        return getSaleFunnelProducts(apiKey, List.of(nmId), dateFrom, dateTo);
    }

    /**
     * Получение аналитики воронки продаж по батчу артикулов (1…20 nmId за запрос).
     *
     * @param apiKey API-ключ
     * @param nmIds артикулы WB
     * @param dateFrom начало периода (yyyy-MM-dd)
     * @param dateTo конец периода (yyyy-MM-dd)
     * @return суточные метрики по всем вернувшимся артикулам
     */
    public WbSaleFunnelResponse getSaleFunnelProducts(
            String apiKey,
            List<Long> nmIds,
            String dateFrom,
            String dateTo
    ) {
        if (nmIds == null || nmIds.isEmpty()) {
            throw new IllegalArgumentException("nmIds не может быть пустым");
        }
        if (nmIds.size() > 20) {
            throw new IllegalArgumentException("nmIds: максимум 20 артикулов за запрос, передано " + nmIds.size());
        }
        String fullUrl = WbApiEventType.ANALYTICS_SALES_FUNNEL_NMID.getDefaultUrl();
        String nmLabel = nmIds.size() == 1 ? String.valueOf(nmIds.get(0)) : ("batch=" + nmIds.size());
        if (nmIds.size() == 1) {
            logWbApiCall(fullUrl, "воронка продаж", nmIds.get(0));
        } else {
            logWbApiCall(fullUrl, "воронка продаж (" + nmLabel + ")");
        }

        LocalDate validatedFromDate = validateAndAdjustDateFrom(dateFrom);
        LocalDate validatedToDate = validateAndAdjustDateTo(dateTo);
        if (validatedFromDate.isAfter(validatedToDate)) {
            validatedToDate = LocalDate.now().minusDays(1);
            validatedFromDate = validatedToDate.minusDays(MAX_ANALYTICS_PERIOD_DAYS - 1);
            log.warn(
                    "Период выходит за пределы допустимого API (макс. последние 7 дней). Обрезаем до {} - {} ({})",
                    validatedFromDate,
                    validatedToDate,
                    nmLabel
            );
        }
        WbSaleFunnelHistoryRequest request = buildWbAnalyticsRequest(nmIds, validatedFromDate, validatedToDate);
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        int maxRetries429 = tokenType == CabinetTokenType.PERSONAL ? maxRetries429Personal : maxRetries429Basic;
        long retryDelayMs429 = WbApiEventType.ANALYTICS_SALES_FUNNEL_NMID.getRequestDelayMs(tokenType);

        try {
            ResponseEntity<String> response = executeWithConnectionRetry(
                    "аналитика воронки продаж WB " + nmLabel,
                    () -> executeWithRetry(
                            fullUrl,
                            apiKey,
                            request,
                            maxRetries429,
                            retryDelayMs429,
                            "воронка продаж"
                    )
            );
            return parseAnalyticsResponse(response, nmLabel);
        } catch (HttpClientErrorException e) {
            throwIf401ScopeNotAllowed(e);
            logWbApiError("аналитика воронки продаж WB " + nmLabel, e);
            throw new RestClientException("Ошибка при получении аналитики воронки продаж: " + e.getMessage(), e);
        }
    }

    /**
     * API отдаёт данные максимум за последнюю неделю (7 дней).
     * Дата начала не может быть раньше (вчера − 6 дней).
     */
    private LocalDate validateAndAdjustDateFrom(String dateFrom) {
        LocalDate from = LocalDate.parse(dateFrom);
        LocalDate yesterday = LocalDate.now().minusDays(1);
        LocalDate earliestAllowed = yesterday.minusDays(MAX_ANALYTICS_PERIOD_DAYS - 1);
        if (from.isBefore(earliestAllowed)) {
            return earliestAllowed;
        }
        return from;
    }

    private LocalDate validateAndAdjustDateTo(String dateTo) {
        LocalDate toDate = LocalDate.parse(dateTo);
        LocalDate yesterday = LocalDate.now().minusDays(1);
        if (toDate.isAfter(yesterday)) {
            log.warn("Дата окончания {} в будущем или сегодня, ограничиваем до вчера ({})", toDate, yesterday);
            return yesterday;
        }
        return toDate;
    }

    private WbSaleFunnelHistoryRequest buildWbAnalyticsRequest(
            List<Long> nmIds,
            LocalDate fromDate,
            LocalDate toDate
    ) {
        long daysBetween = ChronoUnit.DAYS.between(fromDate, toDate);
        if (daysBetween >= MAX_ANALYTICS_PERIOD_DAYS) {
            log.warn(
                    "Период превышает {} дней ({} дней между датами), ограничиваем дату начала",
                    MAX_ANALYTICS_PERIOD_DAYS,
                    daysBetween
            );
            fromDate = toDate.minusDays(MAX_ANALYTICS_PERIOD_DAYS - 1);
        }

        WbSaleFunnelHistoryRequest.Period period = WbSaleFunnelHistoryRequest.Period.builder()
                .start(fromDate.format(DateTimeFormatter.ISO_LOCAL_DATE))
                .end(toDate.format(DateTimeFormatter.ISO_LOCAL_DATE))
                .build();

        return WbSaleFunnelHistoryRequest.builder()
                .selectedPeriod(period)
                .nmIds(nmIds)
                .skipDeletedNm(false)
                .aggregationLevel("day")
                .build();
    }

    private WbSaleFunnelResponse parseAnalyticsResponse(ResponseEntity<String> response, String nmLabel) {
        try {
            List<WbSaleFunnelHistoryResponse> historyResponses = objectMapper.readValue(
                    response.getBody(),
                    objectMapper.getTypeFactory().constructCollectionType(
                            List.class,
                            WbSaleFunnelHistoryResponse.class
                    )
            );
            return convertToWbSaleFunnelResponse(historyResponses);
        } catch (Exception e) {
            log.error("Ошибка при парсинге ответа аналитики ({}): {}", nmLabel, e.getMessage());
            throw new RestClientException("Ошибка при парсинге ответа аналитики: " + e.getMessage(), e);
        }
    }

    private WbSaleFunnelResponse convertToWbSaleFunnelResponse(List<WbSaleFunnelHistoryResponse> historyResponses) {
        List<WbSaleFunnelResponse.DailyData> dailyDataList = new ArrayList<>();

        for (WbSaleFunnelHistoryResponse response : historyResponses) {
            if (response == null || response.getProduct() == null || response.getHistory() == null) {
                continue;
            }
            Long responseNmId = response.getProduct().getNmId();
            if (responseNmId == null) {
                continue;
            }

            for (WbSaleFunnelHistoryResponse.HistoryItem item : response.getHistory()) {
                if (item == null || item.getDate() == null) {
                    continue;
                }

                WbSaleFunnelResponse.DailyData dailyData = WbSaleFunnelResponse.DailyData.builder()
                        .nmId(responseNmId)
                        .dt(item.getDate())
                        .openCardCount(item.getOpenCount())
                        .addToCartCount(item.getCartCount())
                        .ordersCount(item.getOrderCount())
                        .ordersSumRub(item.getOrderSum())
                        .buyoutsCount(item.getBuyoutCount())
                        .buyoutsSumRub(item.getBuyoutSum())
                        .buyoutPercent(item.getBuyoutPercent())
                        .addToCartConversion(item.getAddToCartConversion())
                        .cartToOrderConversion(item.getCartToOrderConversion())
                        .build();

                dailyDataList.add(dailyData);
            }
        }

        return WbSaleFunnelResponse.builder()
                .data(dailyDataList)
                .build();
    }
}

