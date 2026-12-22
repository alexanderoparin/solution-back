package ru.oparin.solution.service.events.payload;

import lombok.Builder;

/**
 * Пара «кампания + артикул» одного запроса {@code /adv/v1/normquery/stats}.
 *
 * @param advertId идентификатор рекламной кампании
 * @param nmId артикул WB
 */
@Builder
public record WbPromotionNormQueryItemPayload(
        Long advertId,
        Long nmId
) {
}
