package ru.oparin.solution.model;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * Типы событий WB API с привязкой к endpoint и лимитам по типу токена.
 * Используется как единый источник метаданных для планировщика и rate-limit.
 */
@Getter
@RequiredArgsConstructor
public enum WbApiEventType {
    CONTENT_CARDS_LIST_PAGE(
            WbApiBaseUrl.CONTENT,
            "/content/v2/get/cards/list",
            1L,
            1L),
    CONTENT_CARDS_TRASH(
            WbApiBaseUrl.CONTENT,
            "/content/v2/get/cards/trash",
            1L,
            1L),
    CONTENT_MEDIA_FILE(
            WbApiBaseUrl.CONTENT,
            "/content/v3/media/file",
            1_800L,
            1L),
    CONTENT_MEDIA_SAVE(
            WbApiBaseUrl.CONTENT,
            "/content/v3/media/save",
            1_800L,
            1L),
    AB_TEST_START(
            WbApiBaseUrl.CONTENT,
            "/content/v3/media/file",
            1L,
            1L),
    AB_TEST_APPLY_PHOTO(
            WbApiBaseUrl.CONTENT,
            "/content/v3/media/file",
            1L,
            1L),
    AB_TEST_STATS_POLL(
            WbApiBaseUrl.PROMOTION,
            "/api/advert/v4/fullstats",
            3_600L,
            20L),
    /** Воронка продаж: до 20 nmId в одном запросе (см. payload nmIds). */
    ANALYTICS_SALES_FUNNEL_NMID(
            WbApiBaseUrl.ANALYTICS,
            "/api/analytics/v3/sales-funnel/products/history",
            1_800L,
            20L),
    PRICES_CABINET_WITH_SPP(
            WbApiBaseUrl.DISCOUNTS_PRICES,
            "/api/v2/list/goods/filter",
            1L,
            1L),
    PROMOTION_COUNT(
            WbApiBaseUrl.PROMOTION,
            "/adv/v1/promotion/count",
            900L,
            1L),
    PROMOTION_ADVERTS_BATCH(
            WbApiBaseUrl.PROMOTION,
            "/api/advert/v3/adverts",
            3_600L,
            1L),
    PROMOTION_STATS_BATCH(
            WbApiBaseUrl.PROMOTION,
            "/api/advert/v4/fullstats",
            3_600L,
            20L),
    PROMOTION_NORMQUERY_STATS_BATCH(
            WbApiBaseUrl.PROMOTION,
            "/adv/v1/normquery/stats",
            30 * 60L,
            6L),
    /** Запуск рекламной кампании (GET /adv/v0/start). */
    PROMOTION_CAMPAIGN_START(
            WbApiBaseUrl.PROMOTION,
            "/adv/v0/start",
            720L,
            1L),
    /** Пауза рекламной кампании (GET /adv/v0/pause). */
    PROMOTION_CAMPAIGN_PAUSE(
            WbApiBaseUrl.PROMOTION,
            "/adv/v0/pause",
            720L,
            1L),
    /**
     * Конфигурация продвижения: валюта профиля и шаги ставок (GET /api/advert/v1/config).
     * Только personal/service-токен.
     */
    PROMOTION_CONFIG(
            WbApiBaseUrl.PROMOTION,
            "/api/advert/v1/config",
            60L,
            1L),
    /** Баланс кабинета продвижения (GET /adv/v1/balance). */
    PROMOTION_BALANCE(
            WbApiBaseUrl.PROMOTION,
            "/adv/v1/balance",
            3_600L,
            1L),
    /**
     * Остатки бюджетов кампаний (POST /api/advert/v2/budget).
     * Персональный токен: интервал 3 с; базовый: 15 мин (лимит WB 4 запроса/час).
     */
    PROMOTION_BUDGET_GET(
            WbApiBaseUrl.PROMOTION,
            "/api/advert/v2/budget",
            900L,
            3L),
    /** Пополнение бюджета кампании (POST /adv/v1/budget/deposit). */
    PROMOTION_BUDGET_DEPOSIT(
            WbApiBaseUrl.PROMOTION,
            "/adv/v1/budget/deposit",
            720L,
            1L),
    /** Отчёт «Оценка товара» по кабинету (POST /api/analytics/v2/item-rating). */
    ANALYTICS_ITEM_RATING_CABINET(
            WbApiBaseUrl.ANALYTICS,
            "/api/analytics/v2/item-rating",
            20L,
            20L),
    PROMOTION_CALENDAR_SYNC_CABINET(
            WbApiBaseUrl.DP_CALENDAR,
            "/api/v1/calendar/promotions",
            3_600L,
            1L),
    PROMOTION_CALENDAR_NOMENCLATURES(
            WbApiBaseUrl.DP_CALENDAR,
            "/api/v1/calendar/promotions/nomenclatures",
            3_600L,
            20L),
    WAREHOUSES_SYNC_CABINET(
            WbApiBaseUrl.SUPPLIES,
            "/api/v1/warehouses",
            43_200L,
            10L),
    STOCKS_BY_NMID(
            WbApiBaseUrl.ANALYTICS,
            "/api/v2/stocks-report/products/sizes",
            1_800L,
            20L),
    /**
     * Список складов продавца (GET marketplace /api/v3/warehouses).
     * Интервал WB — 200 мс; в очереди держим 1 с.
     */
    FBS_WAREHOUSES_SYNC_CABINET(
            WbApiBaseUrl.MARKETPLACE,
            "/api/v3/warehouses",
            1L,
            1L),
    /**
     * Остатки FBS (POST marketplace /api/v3/stocks/{warehouseId}).
     * URI без id, чтобы пауза матчилась по префиксу пути.
     */
    FBS_STOCKS_CABINET(
            WbApiBaseUrl.MARKETPLACE,
            "/api/v3/stocks",
            1L,
            1L),
    COMMON_SELLER_INFO(
            WbApiBaseUrl.COMMON,
            "/api/v1/seller-info",
            1L,
            1L),
    /** Заказы продавца за дату (statistics-api); паузы совпадают с {@code WbHttpSuccessSpacingMsResolver} для этого пути. */
    STATISTICS_SUPPLIER_ORDERS(
            WbApiBaseUrl.STATISTICS,
            "/api/v1/supplier/orders",
            60L,
            60L);

    /** Базовый URL группы WB API для данного события. */
    private final WbApiBaseUrl baseUrl;
    /** URI endpoint внутри выбранного базового URL. */
    private final String uri;
    /** Пауза между запросами для базового токена (сек). */
    private final long requestDelayBasicSeconds;
    /** Пауза между запросами для персонального токена (сек). */
    private final long requestDelayPersonalSeconds;

    /**
     * Возвращает полный URL endpoint по умолчанию (base URL + URI пути).
     *
     * @return полный URL endpoint
     */
    public String getDefaultUrl() {
        return baseUrl.getDefaultBaseUrl() + uri;
    }

    /**
     * Возвращает интервал между запросами к endpoint в миллисекундах для указанного типа токена.
     *
     * @param tokenType тип токена кабинета
     * @return задержка между запросами в миллисекундах
     */
    public long getRequestDelayMs(CabinetTokenType tokenType) {
        long seconds = tokenType == CabinetTokenType.PERSONAL ? requestDelayPersonalSeconds : requestDelayBasicSeconds;
        return seconds * 1_000L;
    }
}