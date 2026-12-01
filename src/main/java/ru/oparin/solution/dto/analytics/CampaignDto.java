package ru.oparin.solution.dto.analytics;

import com.fasterxml.jackson.annotation.JsonFormat;
import lombok.*;

import java.math.BigDecimal;
import java.time.LocalDateTime;

/**
 * DTO для рекламной кампании на странице артикула и на странице «Рекламные кампании».
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CampaignDto {
    /**
     * ID рекламной кампании (advert_id).
     */
    private Long id;
    
    /**
     * Название рекламной кампании.
     */
    private String name;
    
    /**
     * Название типа кампании.
     */
    private String type;
    
    /**
     * Код статуса кампании (4, 7, 9, 11 и т.д.).
     */
    private Integer status;
    
    /**
     * Название статуса кампании.
     */
    private String statusName;
    
    /**
     * Дата создания кампании.
     */
    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime createdAt;

    /**
     * Дата последнего изменения (WB change_time), иначе время последней синхронизации записи в БД.
     */
    @JsonFormat(pattern = "yyyy-MM-dd'T'HH:mm:ss")
    private LocalDateTime updatedAt;
    
    /** Показы (агрегат за период). */
    private Integer views;
    /** Клики. */
    private Integer clicks;
    /** CTR, %. */
    private BigDecimal ctr;
    /** CPC, руб. */
    private BigDecimal cpc;
    /** Затраты, руб. */
    private BigDecimal costs;
    /** Положили в корзину. */
    private Integer cart;
    /** Заказали товаров, шт. */
    private Integer orders;

    /** Количество артикулов в кампании. */
    private Integer articlesCount;

    /** Статус автоматики биддера: OFF, WAITING, RUNNING, SLOT_LIMIT, NO_BUDGET, NO_ACCESS, NO_SLOTS. */
    private String bidderStatus;

    /**
     * Есть ли хотя бы один слот расписания (для тумблера на списке РК).
     * {@code null} — неизвестно / не применимо (например Ozon).
     */
    private Boolean hasScheduleSlots;
}

