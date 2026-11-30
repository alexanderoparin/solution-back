package ru.oparin.solution.service.wb;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.*;
import org.springframework.stereotype.Service;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;
import ru.oparin.solution.dto.wb.*;
import ru.oparin.solution.exception.WbRateLimitDeferException;
import ru.oparin.solution.model.CabinetTokenType;
import ru.oparin.solution.model.WbApiEventType;
import ru.oparin.solution.service.WbPromotionCampaignControlWriteService;

import java.util.*;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Клиент для работы с Promotion API Wildberries (advert-api).
 * Эндпоинты: списки кампаний, детальная информация о кампаниях.
 * Категория WB API: Продвижение.
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class WbPromotionApiClient extends AbstractWbApiClient {

    @Override
    protected WbApiCategory getApiCategory() {
        return WbApiCategory.PROMOTION;
    }

    private static final String PROMOTION_COUNT_OPERATION = "количество кампаний";
    private static final String ADVERTS_V3_OPERATION = "детали кампаний (v3)";
    private static final String PROMOTION_FULLSTATS_OPERATION = "статистика кампаний";
    private static final String NORMQUERY_STATS_OPERATION = "статистика поисковых кластеров";
    private static final String CAMPAIGN_START_OPERATION = "запуск кампании";
    private static final String CAMPAIGN_PAUSE_OPERATION = "пауза кампании";
    private static final String BALANCE_OPERATION = "баланс продвижения";
    private static final String BUDGET_OPERATION = "бюджеты кампаний";
    private static final String BUDGET_DEPOSIT_OPERATION = "пополнение бюджета кампании";
    /** Лимит ID в GET /api/advert/v3/adverts при запросе по advertIds. */
    private static final int ADVERTS_V3_BATCH_SIZE = 50;
    /** Лимит ID в POST /api/advert/v2/budget. */
    private static final int BUDGET_V2_BATCH_SIZE = 50;
    private static final Pattern UNKNOWN_ADVERT_ID = Pattern.compile(
            "advert not found or not belong to the supplier:\\s*(\\d+)",
            Pattern.CASE_INSENSITIVE);

    @Value("${wb.retries.max-429-basic}")
    private int maxRetries429Basic;
    @Value("${wb.retries.max-429-personal}")
    private int maxRetries429Personal;

    private final WbApiTokenTypeResolver tokenTypeResolver;

    /**
     * Получение списка кампаний, сгруппированных по типам и статусам.
     * При таймауте или ошибке соединения (в т.ч. UnknownHostException) выполняются ретраи.
     *
     * @param apiKey API ключ продавца
     * @return список кампаний по типам и статусам
     */
    public WbPromotionCountResponse getPromotionCount(String apiKey) {
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        return executeWith429Retry(
                "количество кампаний по типам",
                WbApiEventType.PROMOTION_COUNT.getUri(),
                PROMOTION_COUNT_OPERATION,
                tokenType,
                () -> executeWithConnectionRetry("количество кампаний по типам", () -> getPromotionCountOnce(apiKey)));
    }

    private WbPromotionCountResponse getPromotionCountOnce(String apiKey) {
        HttpHeaders headers = createAuthHeaders(apiKey);
        HttpEntity<String> entity = new HttpEntity<>(headers);
        String url = WbApiEventType.PROMOTION_COUNT.getDefaultUrl();
        logWbApiCall(url, "количество кампаний по типам");

        try {
            ResponseEntity<String> response = restTemplate.exchange(
                    url,
                    HttpMethod.GET,
                    entity,
                    String.class
            );

            validateResponse(response);

            WbPromotionCountResponse countResponse = objectMapper.readValue(
                    response.getBody(),
                    WbPromotionCountResponse.class
            );

            log.info("Получено групп кампаний: {}, всего кампаний: {}",
                    countResponse.getAdverts() != null ? countResponse.getAdverts().size() : 0,
                    countResponse.getAll() != null ? countResponse.getAll() : 0);

            return countResponse;

        } catch (HttpClientErrorException e) {
            throwIf401ScopeNotAllowed(e);
            logWbApiError("список кампаний WB", e);
            throw new RestClientException("Ошибка при получении списка кампаний: " + e.getMessage(), e);
        } catch (RestClientException e) {
            throw e;
        } catch (Exception e) {
            logIoErrorOrFull("получении списка кампаний", e);
            throw new RestClientException("Ошибка при получении списка кампаний: " + e.getMessage(), e);
        }
    }

    /**
     * Получение детальной информации о кампаниях (GET /api/advert/v3/adverts).
     * Поддерживаются кампании с единой, ручной и CPC-моделью оплаты. Максимум 50 ID за запрос.
     * При таймауте или ошибке соединения выполняются ретраи.
     *
     * @param apiKey API ключ продавца
     * @param campaignIds список ID кампаний (рекомендуется не более 50)
     * @return детальная информация о кампаниях в формате WbPromotionAdvertsResponse
     */
    public WbPromotionAdvertsResponse getAdvertsV3(String apiKey, List<Long> campaignIds) {
        if (campaignIds == null || campaignIds.isEmpty()) {
            return WbPromotionAdvertsResponse.builder().adverts(Collections.emptyList()).build();
        }
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        return executeWith429Retry(
                ADVERTS_V3_OPERATION,
                WbApiEventType.PROMOTION_ADVERTS_BATCH.getUri(),
                ADVERTS_V3_OPERATION,
                tokenType,
                () -> executeWithConnectionRetry(ADVERTS_V3_OPERATION, () -> getAdvertsV3Once(apiKey, campaignIds)));
    }

    /**
     * Запуск рекламной кампании (GET /adv/v0/start). Допустимые статусы WB: 4, 11.
     *
     * @param apiKey API-ключ кабинета
     * @param advertId ID кампании в WB
     */
    public void startCampaign(String apiKey, long advertId) {
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        executeWith429Retry(
                CAMPAIGN_START_OPERATION,
                WbApiEventType.PROMOTION_CAMPAIGN_START.getUri(),
                CAMPAIGN_START_OPERATION,
                tokenType,
                () -> executeWithConnectionRetry(CAMPAIGN_START_OPERATION,
                        () -> invokeCampaignControlOnce(apiKey, advertId, WbApiEventType.PROMOTION_CAMPAIGN_START)));
    }

    /**
     * Пауза рекламной кампании (GET /adv/v0/pause). Допустимый статус WB: 9.
     *
     * @param apiKey API-ключ кабинета
     * @param advertId ID кампании в WB
     */
    public void pauseCampaign(String apiKey, long advertId) {
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        executeWith429Retry(
                CAMPAIGN_PAUSE_OPERATION,
                WbApiEventType.PROMOTION_CAMPAIGN_PAUSE.getUri(),
                CAMPAIGN_PAUSE_OPERATION,
                tokenType,
                () -> executeWithConnectionRetry(CAMPAIGN_PAUSE_OPERATION,
                        () -> invokeCampaignControlOnce(apiKey, advertId, WbApiEventType.PROMOTION_CAMPAIGN_PAUSE)));
    }

    private Void invokeCampaignControlOnce(String apiKey, long advertId, WbApiEventType eventType) {
        HttpHeaders headers = createAuthHeaders(apiKey);
        HttpEntity<String> entity = new HttpEntity<>(headers);
        String url = UriComponentsBuilder.fromHttpUrl(eventType.getDefaultUrl())
                .queryParam("id", advertId)
                .toUriString();
        logWbApiCall(url, eventType == WbApiEventType.PROMOTION_CAMPAIGN_START ? CAMPAIGN_START_OPERATION : CAMPAIGN_PAUSE_OPERATION);
        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
            // Swagger: 200 «Успешно» без content (08-promotion.yaml — /adv/v0/start, /adv/v0/pause)
            validateResponse(response, true);
            return null;
        } catch (HttpClientErrorException e) {
            throwIf401ScopeNotAllowed(e);
            String userMessage = extractCampaignControlErrorMessage(e);
            logWbApiError(eventType.getUri(), e);
            throw new RestClientException(userMessage != null ? userMessage : e.getMessage(), e);
        } catch (WbRateLimitDeferException e) {
            throw e;
        } catch (RestClientException e) {
            throw e;
        } catch (Exception e) {
            logIoErrorOrFull(eventType.getUri(), e);
            throw new RestClientException("Ошибка при управлении кампанией: " + e.getMessage(), e);
        }
    }

    private String extractCampaignControlErrorMessage(HttpClientErrorException e) {
        if (WbPromotionCampaignControlWriteService.isReadOnlyTokenError(e)) {
            return WbPromotionCampaignControlWriteService.READ_ONLY_USER_MESSAGE;
        }
        String body = e.getResponseBodyAsString();
        if (body == null || body.isBlank()) {
            if (e.getStatusCode().value() == 422) {
                return "Статус кампании не изменён";
            }
            return null;
        }
        if (body.contains("\"detail\"")) {
            try {
                WbApiProblemResponse problem = objectMapper.readValue(body, WbApiProblemResponse.class);
                if (problem.getDetail() != null && !problem.getDetail().isBlank()) {
                    return problem.getDetail();
                }
            } catch (Exception ignored) {
                // fall through
            }
        }
        try {
            WbApiSimpleErrorResponse simple = objectMapper.readValue(body, WbApiSimpleErrorResponse.class);
            if (simple.getErrorText() != null && !simple.getErrorText().isBlank()) {
                return simple.getErrorText();
            }
        } catch (Exception ignored) {
            // fall through
        }
        if (e.getStatusCode().value() == 422) {
            return body.length() > 200 ? body.substring(0, 200) : body;
        }
        return null;
    }

    private WbPromotionAdvertsResponse getAdvertsV3Once(String apiKey, List<Long> campaignIds) {
        List<Long> batch = campaignIds.size() > ADVERTS_V3_BATCH_SIZE
                ? campaignIds.subList(0, ADVERTS_V3_BATCH_SIZE)
                : campaignIds;

        HttpHeaders headers = createAuthHeaders(apiKey);
        HttpEntity<String> entity = new HttpEntity<>(headers);
        UriComponentsBuilder uriBuilder = UriComponentsBuilder.fromHttpUrl(WbApiEventType.PROMOTION_ADVERTS_BATCH.getDefaultUrl())
                .queryParam("advertIds", batch.stream().map(String::valueOf).collect(Collectors.joining(",")));
        String url = uriBuilder.toUriString();
        logWbApiCall(url, ADVERTS_V3_OPERATION);

        try {
            ResponseEntity<String> response = restTemplate.exchange(
                    url,
                    HttpMethod.GET,
                    entity,
                    String.class
            );
            validateResponse(response);

            WbAdvertsV3Response v3Response = objectMapper.readValue(response.getBody(), WbAdvertsV3Response.class);
            List<WbPromotionAdvertsResponse.Campaign> campaigns = v3Response.getAdverts() == null
                    ? Collections.emptyList()
                    : v3Response.getAdverts().stream()
                            .map(this::convertV3AdvertToCampaign)
                            .filter(java.util.Objects::nonNull)
                            .collect(Collectors.toList());

            log.info("Получено кампаний: {}", campaigns.size());
            return WbPromotionAdvertsResponse.builder().adverts(campaigns).build();
        } catch (HttpClientErrorException e) {
            throwIf401ScopeNotAllowed(e);
            logWbApiError("детальная информация о кампаниях WB", e);
            throw new RestClientException("Ошибка при получении детальной информации о кампаниях: " + e.getMessage(), e);
        } catch (RestClientException e) {
            throw e;
        } catch (Exception e) {
            logIoErrorOrFull("получении детальной информации о кампаниях", e);
            throw new RestClientException("Ошибка при получении детальной информации о кампаниях: " + e.getMessage(), e);
        }
    }

    /**
     * Маппинг v3 → внутренний Campaign.
     * Тип ставки в v3 нет: {@code placements} содержит {@code combined} → unified (8/2), иначе manual (9/1).
     */
    private WbPromotionAdvertsResponse.Campaign convertV3AdvertToCampaign(WbAdvertsV3Response.Advert v3) {
        if (v3 == null || v3.getAdvertId() == null) {
            return null;
        }
        boolean unified = isUnifiedPlacement(v3.getSettings() != null ? v3.getSettings().getPlacements() : null);
        int type = unified ? 8 : 9;
        Integer bidTypeCode = unified ? 2 : 1;
        String name = v3.getSettings() != null ? v3.getSettings().getName() : null;
        WbAdvertsV3Response.Timestamps ts = v3.getTimestamps();
        List<Long> nmIds = v3.getNms() == null ? new ArrayList<>()
                : v3.getNms().stream()
                        .map(WbAdvertsV3Response.NmSetting::getNmId)
                        .filter(java.util.Objects::nonNull)
                        .collect(Collectors.toList());
        return WbPromotionAdvertsResponse.Campaign.builder()
                .advertId(v3.getAdvertId())
                .name(name)
                .type(type)
                .status(v3.getStatus())
                .bidType(bidTypeCode)
                .paymentType(v3.getSettings() != null ? v3.getSettings().getPaymentType() : null)
                .startTime(ts != null ? ts.getStarted() : null)
                .endTime(ts != null ? ts.getEnded() : null)
                .createTime(ts != null ? ts.getCreated() : null)
                .changeTime(ts != null ? ts.getUpdated() : null)
                .nmIds(nmIds)
                .build();
    }

    /**
     * Единая ставка: в placements есть {@code combined}.
     */
    private static boolean isUnifiedPlacement(List<String> placements) {
        if (placements == null || placements.isEmpty()) {
            return false;
        }
        return placements.stream().anyMatch(p -> p != null && "combined".equalsIgnoreCase(p));
    }

    /**
     * Получение статистики по кампаниям.
     * GET /api/advert/v4/fullstats — плоский формат с placement и conversionType.
     * При таймауте, ошибке соединения или DNS (в т.ч. UnknownHostException) выполняются ретраи.
     *
     * @param apiKey API ключ продавца
     * @param request запрос статистики
     * @return статистика по кампаниям (rows)
     */
    public WbPromotionFullStatsV4Response getPromotionFullStats(String apiKey, WbPromotionFullStatsRequest request) {
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        return executeWith429Retry(
                "статистика кампаний за период",
                WbApiEventType.PROMOTION_STATS_BATCH.getUri(),
                PROMOTION_FULLSTATS_OPERATION,
                tokenType,
                () -> executeWithConnectionRetry("статистика кампаний за период", () -> {
            HttpHeaders headers = createAuthHeaders(apiKey);
            HttpEntity<String> entity = new HttpEntity<>(headers);

            UriComponentsBuilder uriBuilder = UriComponentsBuilder.fromHttpUrl(WbApiEventType.PROMOTION_STATS_BATCH.getDefaultUrl());
            addQueryParameters(uriBuilder, request);
            String url = uriBuilder.toUriString();
            logWbApiCall(url, "статистика кампаний за период");

            try {
                ResponseEntity<String> response = restTemplate.exchange(
                        url,
                        HttpMethod.GET,
                        entity,
                        String.class
                );

                validateResponse(response);

                WbPromotionFullStatsV4Response statsResponse = objectMapper.readValue(
                        response.getBody(),
                        WbPromotionFullStatsV4Response.class
                );

                int rowCount = statsResponse != null && statsResponse.getRows() != null
                        ? statsResponse.getRows().size()
                        : 0;
                log.info("Получено строк fullstats v4: {}", rowCount);

                return statsResponse != null ? statsResponse : WbPromotionFullStatsV4Response.builder().rows(List.of()).build();

            } catch (HttpClientErrorException e) {
                throwIf401ScopeNotAllowed(e);
                logWbApiError("статистика кампаний WB", e);
                throw e;
            } catch (RestClientException e) {
                throw e;
            } catch (Exception e) {
                logIoErrorOrFull("получении статистики кампаний", e);
                throw new RestClientException("Ошибка при получении статистики кампаний: " + e.getMessage(), e);
            }
        }));
    }

    /**
     * Статистика по поисковым кластерам с детализацией по дням.
     * POST /adv/v1/normquery/stats
     */
    public WbNormQueryStatsResponse postNormQueryStats(String apiKey, WbNormQueryStatsRequest request) {
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        return executeWith429Retry(
                "статистика поисковых кластеров",
                WbApiEventType.PROMOTION_NORMQUERY_STATS_BATCH.getUri(),
                NORMQUERY_STATS_OPERATION,
                tokenType,
                () -> executeWithConnectionRetry("статистика поисковых кластеров", () -> {
                    HttpHeaders headers = createAuthHeaders(apiKey);
                    headers.set("Content-Type", "application/json");
                    HttpEntity<WbNormQueryStatsRequest> entity = new HttpEntity<>(request, headers);
                    String url = WbApiEventType.PROMOTION_NORMQUERY_STATS_BATCH.getDefaultUrl();
                    logWbApiCall(url, "статистика поисковых кластеров");
                    try {
                        ResponseEntity<String> response = restTemplate.exchange(
                                url,
                                HttpMethod.POST,
                                entity,
                                String.class
                        );
                        validateResponse(response);
                        WbNormQueryStatsResponse body = objectMapper.readValue(
                                response.getBody(),
                                WbNormQueryStatsResponse.class
                        );
                        int items = body != null && body.getItems() != null ? body.getItems().size() : 0;
                        log.info("Получено элементов normquery stats: {}", items);
                        return body;
                    } catch (HttpClientErrorException e) {
                        throwIf401ScopeNotAllowed(e);
                        logWbApiError("статистика поисковых кластеров WB", e);
                        throw e;
                    } catch (WbRateLimitDeferException e) {
                        throw e;
                    } catch (RestClientException e) {
                        throw e;
                    } catch (Exception e) {
                        logIoErrorOrFull("получении статистики поисковых кластеров", e);
                        throw new RestClientException(
                                "Ошибка при получении статистики поисковых кластеров: " + e.getMessage(), e);
                    }
                }));
    }

    private <T> T executeWith429Retry(
            String context,
            String endpoint,
            String operation,
            CabinetTokenType tokenType,
            Callable<T> attempt
    ) {
        int maxRetries429 = tokenType == CabinetTokenType.PERSONAL ? maxRetries429Personal : maxRetries429Basic;
        for (int retry = 1; retry <= maxRetries429; retry++) {
            try {
                return attempt.call();
            } catch (HttpClientErrorException e) {
                if (e.getStatusCode().value() == 429 && retry < maxRetries429) {
                    log429AndDefer(context, endpoint, operation, retry, maxRetries429, tokenType, e);
                }
                throw e;
            } catch (WbRateLimitDeferException e) {
                throw e;
            } catch (RestClientException e) {
                if (e.getMessage() != null && e.getMessage().contains("429") && retry < maxRetries429) {
                    log429AndDefer(context, endpoint, operation, retry, maxRetries429, tokenType, null);
                }
                throw e;
            } catch (Exception e) {
                throw new RestClientException("Ошибка при " + context + ": " + e.getMessage(), e);
            }
        }
        throw new RestClientException("Не удалось выполнить " + context + " после " + maxRetries429 + " попыток");
    }

    private void log429AndDefer(
            String context,
            String endpoint,
            String operation,
            int retry,
            int maxRetries429,
            CabinetTokenType tokenType,
            HttpClientErrorException e
    ) {
        log429Metric(endpoint, operation);
        WbApiEventType eventType = resolveEventTypeByEndpoint(endpoint);
        long delayMs = eventType.getRequestDelayMs(tokenType);
        if (e != null) {
            Integer sec = Wb429RateLimitHeadersLogger.parseRetryAfterSeconds(e);
            if (sec != null && sec > 0) {
                delayMs = Math.min((long) sec * 1000L, (long) Integer.MAX_VALUE);
            }
        }
        WbApiEventAttemptContext.AttemptDisplay display =
                WbApiEventAttemptContext.resolveAttemptDisplay(retry, maxRetries429);
        log.warn("WB promotion 429 при {} (попытка {}/{}). Отложенный повтор через {} мс (без sleep).",
                context, display.attempt(), display.maxAttempts(), delayMs);
        throwDeferAfterMillis("WB promotion 429 при " + context, delayMs);
    }

    private WbApiEventType resolveEventTypeByEndpoint(String endpoint) {
        if (WbApiEventType.PROMOTION_STATS_BATCH.getUri().equals(endpoint)) {
            return WbApiEventType.PROMOTION_STATS_BATCH;
        }
        if (WbApiEventType.PROMOTION_NORMQUERY_STATS_BATCH.getUri().equals(endpoint)) {
            return WbApiEventType.PROMOTION_NORMQUERY_STATS_BATCH;
        }
        if (WbApiEventType.PROMOTION_ADVERTS_BATCH.getUri().equals(endpoint)) {
            return WbApiEventType.PROMOTION_ADVERTS_BATCH;
        }
        if (WbApiEventType.PROMOTION_CAMPAIGN_START.getUri().equals(endpoint)) {
            return WbApiEventType.PROMOTION_CAMPAIGN_START;
        }
        if (WbApiEventType.PROMOTION_CAMPAIGN_PAUSE.getUri().equals(endpoint)) {
            return WbApiEventType.PROMOTION_CAMPAIGN_PAUSE;
        }
        if (WbApiEventType.PROMOTION_BUDGET_GET.getUri().equals(endpoint)) {
            return WbApiEventType.PROMOTION_BUDGET_GET;
        }
        if (WbApiEventType.PROMOTION_BUDGET_DEPOSIT.getUri().equals(endpoint)) {
            return WbApiEventType.PROMOTION_BUDGET_DEPOSIT;
        }
        if (WbApiEventType.PROMOTION_BALANCE.getUri().equals(endpoint)) {
            return WbApiEventType.PROMOTION_BALANCE;
        }
        if (WbApiEventType.PROMOTION_CONFIG.getUri().equals(endpoint)) {
            return WbApiEventType.PROMOTION_CONFIG;
        }
        return WbApiEventType.PROMOTION_COUNT;
    }

    /**
     * Конфигурация продвижения: валюта профиля и шаги ставок.
     * GET /api/advert/v1/config (personal/service).
     *
     * @param apiKey API ключ продавца
     * @return конфигурация профиля
     */
    public WbPromotionConfigResponse getPromotionConfig(String apiKey) {
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        return executeWith429Retry(
                "конфиг продвижения",
                WbApiEventType.PROMOTION_CONFIG.getUri(),
                "конфиг продвижения",
                tokenType,
                () -> executeWithConnectionRetry("конфиг продвижения", () -> getPromotionConfigOnce(apiKey)));
    }

    private WbPromotionConfigResponse getPromotionConfigOnce(String apiKey) {
        HttpHeaders headers = createAuthHeaders(apiKey);
        HttpEntity<String> entity = new HttpEntity<>(headers);
        String url = WbApiEventType.PROMOTION_CONFIG.getDefaultUrl();
        logWbApiCall(url, "конфиг продвижения");
        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
            validateResponse(response);
            WbPromotionConfigResponse parsed = objectMapper.readValue(response.getBody(), WbPromotionConfigResponse.class);
            log.info("Конфиг продвижения: currency={}", parsed != null ? parsed.getCurrency() : null);
            return parsed != null ? parsed : WbPromotionConfigResponse.builder().build();
        } catch (HttpClientErrorException e) {
            throwIf401ScopeNotAllowed(e);
            logWbApiError("конфиг продвижения WB", e);
            throw e;
        } catch (RestClientException e) {
            throw e;
        } catch (Exception e) {
            logIoErrorOrFull("конфиге продвижения", e);
            throw new RestClientException("Ошибка при получении конфига продвижения: " + e.getMessage(), e);
        }
    }

    /**
     * Баланс кабинета продвижения (GET /adv/v1/balance).
     */
    public WbPromotionBalanceResponse getBalance(String apiKey) {
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        return executeWith429Retry(
                BALANCE_OPERATION,
                WbApiEventType.PROMOTION_BALANCE.getUri(),
                BALANCE_OPERATION,
                tokenType,
                () -> executeWithConnectionRetry(BALANCE_OPERATION, () -> getBalanceOnce(apiKey)));
    }

    /**
     * Остаток бюджета одной кампании (POST /api/advert/v2/budget с одним ID).
     */
    public WbPromotionBudgetResponse getCampaignBudget(String apiKey, long advertId) {
        Integer total = getCampaignBudgets(apiKey, List.of(advertId)).get(advertId);
        if (total == null) {
            return WbPromotionBudgetResponse.builder().build();
        }
        return WbPromotionBudgetResponse.builder().total(total).build();
    }

    /**
     * Остатки бюджетов кампаний (POST /api/advert/v2/budget), пачки до 50 ID.
     * Чужой или несуществующий ID выкидывается, запрос повторяется по оставшимся.
     *
     * @return advertId → total ₽; завершённые РК в мапе отсутствуют
     */
    public Map<Long, Integer> getCampaignBudgets(String apiKey, List<Long> advertIds) {
        if (advertIds == null || advertIds.isEmpty()) {
            return Map.of();
        }
        List<Long> distinct = advertIds.stream()
                .filter(id -> id != null && id > 0)
                .distinct()
                .collect(Collectors.toList());
        if (distinct.isEmpty()) {
            return Map.of();
        }
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        Map<Long, Integer> totals = new LinkedHashMap<>();
        for (int from = 0; from < distinct.size(); from += BUDGET_V2_BATCH_SIZE) {
            int to = Math.min(from + BUDGET_V2_BATCH_SIZE, distinct.size());
            List<Long> chunk = List.copyOf(distinct.subList(from, to));
            totals.putAll(executeWith429Retry(
                    BUDGET_OPERATION,
                    WbApiEventType.PROMOTION_BUDGET_GET.getUri(),
                    BUDGET_OPERATION,
                    tokenType,
                    () -> executeWithConnectionRetry(BUDGET_OPERATION,
                            () -> getCampaignBudgetsDroppingUnknown(apiKey, chunk))));
        }
        return totals;
    }

    /**
     * Пополнение бюджета кампании (POST /adv/v1/budget/deposit).
     * При {@code returnBudget=true} в теле запроса в ответе WB приходит актуальный бюджет.
     */
    public WbPromotionBudgetResponse depositCampaignBudget(String apiKey, long advertId, WbPromotionBudgetDepositRequest request) {
        CabinetTokenType tokenType = tokenTypeResolver.resolveByApiKey(apiKey);
        return executeWith429Retry(
                BUDGET_DEPOSIT_OPERATION,
                WbApiEventType.PROMOTION_BUDGET_DEPOSIT.getUri(),
                BUDGET_DEPOSIT_OPERATION,
                tokenType,
                () -> executeWithConnectionRetry(BUDGET_DEPOSIT_OPERATION,
                        () -> depositCampaignBudgetOnce(apiKey, advertId, request)));
    }

    private WbPromotionBalanceResponse getBalanceOnce(String apiKey) {
        HttpHeaders headers = createAuthHeaders(apiKey);
        HttpEntity<String> entity = new HttpEntity<>(headers);
        String url = WbApiEventType.PROMOTION_BALANCE.getDefaultUrl();
        logWbApiCall(url, BALANCE_OPERATION);
        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.GET, entity, String.class);
            validateResponse(response);
            String body = response.getBody();
            WbPromotionBalanceResponse parsed = objectMapper.readValue(body, WbPromotionBalanceResponse.class);
            // На случай нестандартного JSON — добираем bonus/cashbacks из дерева.
            if (parsed != null && body != null && !body.isBlank()) {
                enrichBalanceFromRawJson(parsed, body);
            }
            return parsed;
        } catch (HttpClientErrorException e) {
            throwIf401ScopeNotAllowed(e);
            logWbApiError(BALANCE_OPERATION, e);
            throw new RestClientException("Ошибка при получении баланса: " + e.getMessage(), e);
        } catch (Exception e) {
            logIoErrorOrFull(BALANCE_OPERATION, e);
            throw new RestClientException("Ошибка при получении баланса: " + e.getMessage(), e);
        }
    }

    /**
     * Подстраховывает парсинг {@code bonus} / {@code cashbacks}, если bean-маппинг их не заполнил.
     */
    private void enrichBalanceFromRawJson(WbPromotionBalanceResponse parsed, String body) {
        try {
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(body);
            if (parsed.getBonus() == null && root.has("bonus") && !root.get("bonus").isNull()) {
                parsed.setBonus(root.get("bonus").asInt());
            }
            if ((parsed.getCashbacks() == null || parsed.getCashbacks().isEmpty())
                    && root.has("cashbacks")
                    && root.get("cashbacks").isArray()) {
                java.util.List<WbPromotionBalanceResponse.Cashback> list = new java.util.ArrayList<>();
                for (com.fasterxml.jackson.databind.JsonNode node : root.get("cashbacks")) {
                    Integer sum = node.has("sum") && !node.get("sum").isNull() ? node.get("sum").asInt() : null;
                    Integer percent = node.has("percent") && !node.get("percent").isNull()
                            ? node.get("percent").asInt() : null;
                    String expiration = null;
                    if (node.has("expiration_date") && !node.get("expiration_date").isNull()) {
                        expiration = node.get("expiration_date").asText();
                    } else if (node.has("expirationDate") && !node.get("expirationDate").isNull()) {
                        expiration = node.get("expirationDate").asText();
                    }
                    list.add(new WbPromotionBalanceResponse.Cashback(sum, percent, expiration));
                }
                parsed.setCashbacks(list);
            }
        } catch (Exception e) {
            log.debug("Не удалось дообогатить баланс из raw JSON: {}", e.getMessage());
        }
    }

    /**
     * Повторяет пачку, выкидывая ID, которые WB не находит или которые чужие.
     */
    private Map<Long, Integer> getCampaignBudgetsDroppingUnknown(String apiKey, List<Long> advertIds) {
        Set<Long> remaining = new LinkedHashSet<>(advertIds);
        while (!remaining.isEmpty()) {
            try {
                return getCampaignBudgetsOnce(apiKey, List.copyOf(remaining));
            } catch (HttpClientErrorException e) {
                throwIf401ScopeNotAllowed(e);
                if (e.getStatusCode().value() == 429) {
                    throw e;
                }
                Long unknownId = extractUnknownAdvertId(e, remaining);
                if (unknownId == null || !remaining.remove(unknownId)) {
                    logWbApiError(BUDGET_OPERATION, e);
                    throw new RestClientException("Ошибка при получении бюджетов: " + e.getMessage(), e);
                }
                log.warn("WB v2 budget: пропускаем advertId={} ({})", unknownId, e.getStatusCode().value());
            }
        }
        return Map.of();
    }

    private Map<Long, Integer> getCampaignBudgetsOnce(String apiKey, List<Long> advertIds) {
        HttpHeaders headers = createAuthHeaders(apiKey);
        headers.setContentType(MediaType.APPLICATION_JSON);
        WbPromotionBudgetBatchRequest body = WbPromotionBudgetBatchRequest.builder()
                .advertIds(advertIds)
                .build();
        HttpEntity<WbPromotionBudgetBatchRequest> entity = new HttpEntity<>(body, headers);
        String url = WbApiEventType.PROMOTION_BUDGET_GET.getDefaultUrl();
        String advertIdList = advertIds.stream()
                .map(String::valueOf)
                .collect(Collectors.joining(","));
        logWbApiCall(url, BUDGET_OPERATION + " ids=" + advertIdList);
        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            validateResponse(response);
            WbPromotionBudgetBatchResponse parsed = objectMapper.readValue(
                    response.getBody(), WbPromotionBudgetBatchResponse.class);
            Map<Long, Integer> totals = new LinkedHashMap<>();
            if (parsed != null && parsed.getAdverts() != null) {
                for (WbPromotionBudgetBatchResponse.AdvertBudget item : parsed.getAdverts()) {
                    if (item != null && item.getAdvertId() != null && item.getTotal() != null) {
                        totals.put(item.getAdvertId(), item.getTotal());
                    }
                }
            }
            return totals;
        } catch (HttpClientErrorException e) {
            throw e;
        } catch (Exception e) {
            logIoErrorOrFull(BUDGET_OPERATION, e);
            throw new RestClientException("Ошибка при получении бюджетов: " + e.getMessage(), e);
        }
    }

    /**
     * ID из 400 «advert not found or not belong to the supplier: N» либо единственный ID при 404.
     */
    private Long extractUnknownAdvertId(HttpClientErrorException e, Set<Long> remaining) {
        int status = e.getStatusCode().value();
        String body = e.getResponseBodyAsString();
        if (body != null && !body.isBlank()) {
            Matcher matcher = UNKNOWN_ADVERT_ID.matcher(body);
            if (matcher.find()) {
                try {
                    return Long.parseLong(matcher.group(1));
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        if (status == 404 && remaining.size() == 1) {
            return remaining.iterator().next();
        }
        return null;
    }

    private WbPromotionBudgetResponse depositCampaignBudgetOnce(String apiKey, long advertId, WbPromotionBudgetDepositRequest request) {
        HttpHeaders headers = createAuthHeaders(apiKey);
        headers.setContentType(MediaType.APPLICATION_JSON);
        HttpEntity<WbPromotionBudgetDepositRequest> entity = new HttpEntity<>(request, headers);
        String url = UriComponentsBuilder.fromHttpUrl(WbApiEventType.PROMOTION_BUDGET_DEPOSIT.getDefaultUrl())
                .queryParam("id", advertId)
                .toUriString();
        logWbApiCall(url, BUDGET_DEPOSIT_OPERATION);
        try {
            ResponseEntity<String> response = restTemplate.exchange(url, HttpMethod.POST, entity, String.class);
            validateResponse(response, true);
            if (response.getBody() == null || response.getBody().isBlank()) {
                return null;
            }
            return objectMapper.readValue(response.getBody(), WbPromotionBudgetResponse.class);
        } catch (HttpClientErrorException e) {
            throwIf401ScopeNotAllowed(e);
            logWbApiError(BUDGET_DEPOSIT_OPERATION, e);
            throw new RestClientException("Ошибка при пополнении бюджета: " + e.getMessage(), e);
        } catch (Exception e) {
            logIoErrorOrFull(BUDGET_DEPOSIT_OPERATION, e);
            throw new RestClientException("Ошибка при пополнении бюджета: " + e.getMessage(), e);
        }
    }

    private void addQueryParameters(UriComponentsBuilder uriBuilder, WbPromotionFullStatsRequest request) {
        if (request.getAdvertId() != null && !request.getAdvertId().isEmpty()) {
            String idsParam = request.getAdvertId().stream()
                    .map(String::valueOf)
                    .collect(Collectors.joining(","));
            uriBuilder.queryParam("advertIds", idsParam);
        }
        uriBuilder.queryParam("beginDate", request.getDateFrom());
        uriBuilder.queryParam("endDate", request.getDateTo());
    }
}

