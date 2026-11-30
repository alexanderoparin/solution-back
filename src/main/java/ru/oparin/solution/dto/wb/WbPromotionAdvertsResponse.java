package ru.oparin.solution.dto.wb;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.*;

import java.util.List;

/**
 * Внутренний DTO детальной информации о кампаниях после маппинга из GET /api/advert/v3/adverts.
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class WbPromotionAdvertsResponse {

    /**
     * Список кампаний.
     */
    @JsonProperty("adverts")
    private List<Campaign> adverts;

    /**
     * Информация о кампании.
     */
    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Campaign {
        /**
         * ID кампании.
         */
        @JsonProperty("advertId")
        private Long advertId;

        /**
         * Название кампании.
         */
        @JsonProperty("name")
        private String name;

        /**
         * Тип кампании.
         */
        @JsonProperty("type")
        private Integer type;

        /**
         * Статус кампании.
         */
        @JsonProperty("status")
        private Integer status;

        /**
         * Тип ставки: 1 - "manual" (ручная), 2 - "unified" (единая).
         */
        @JsonProperty("bid_type")
        private Integer bidType;

        /**
         * Модель оплаты: cpm — за показы, cpc — за клики.
         */
        @JsonProperty("payment_type")
        private String paymentType;

        /**
         * Дата начала кампании.
         */
        @JsonProperty("startTime")
        private String startTime;

        /**
         * Дата окончания кампании.
         */
        @JsonProperty("endTime")
        private String endTime;

        /**
         * Дата создания кампании.
         */
        @JsonProperty("createTime")
        private String createTime;

        /**
         * Дата последнего изменения.
         */
        @JsonProperty("changeTime")
        private String changeTime;

        /**
         * Список артикулов (nmId), участвующих в кампании.
         */
        @JsonProperty("nmIds")
        private List<Long> nmIds;
    }
}

