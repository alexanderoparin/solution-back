package ru.oparin.solution.dto.wb;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.*;

import java.util.List;

/**
 * DTO ответа GET /api/advert/v3/adverts — информация о кампаниях.
 * Документация: promotion#tag/campaigns/operation/getV3Adverts.
 */
@Getter
@Setter
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonIgnoreProperties(ignoreUnknown = true)
public class WbAdvertsV3Response {

    @JsonProperty("adverts")
    private List<Advert> adverts;

    /**
     * Курсор пагинации; пустая строка — все кампании получены.
     */
    @JsonProperty("next")
    private String next;

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Advert {
        @JsonProperty("advertId")
        private Long advertId;

        @JsonProperty("status")
        private Integer status;

        @JsonProperty("timestamps")
        private Timestamps timestamps;

        @JsonProperty("settings")
        private Settings settings;

        @JsonProperty("nms")
        private List<NmSetting> nms;

        @JsonProperty("currency")
        private String currency;

        @JsonProperty("restrictions")
        private Restrictions restrictions;
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Settings {
        @JsonProperty("paymentType")
        private String paymentType;

        @JsonProperty("name")
        private String name;

        /**
         * Места размещения: {@code search}, {@code recommendations}, {@code combined}.
         */
        @JsonProperty("placements")
        private List<String> placements;
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NmSetting {
        @JsonProperty("nmId")
        private Long nmId;

        @JsonProperty("subject")
        private Subject subject;

        @JsonProperty("bids")
        private List<Bid> bids;
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Bid {
        @JsonProperty("type")
        private String type;

        @JsonProperty("value")
        private Long value;
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Subject {
        @JsonProperty("id")
        private Long id;

        @JsonProperty("name")
        private String name;
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Timestamps {
        @JsonProperty("created")
        private String created;

        @JsonProperty("updated")
        private String updated;

        @JsonProperty("started")
        private String started;

        @JsonProperty("ended")
        private String ended;
    }

    @Getter
    @Setter
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class Restrictions {
        @JsonProperty("canChangeNms")
        private Boolean canChangeNms;
    }
}
