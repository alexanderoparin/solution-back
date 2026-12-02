package ru.oparin.solution.dto.analytics.manage;

import lombok.AllArgsConstructor;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

/**
 * Включение или выключение паузы РК вне активного слота расписания.
 */
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class CampaignPauseOutsideSlotRequestDto {

    /**
     * {@code true} — стопать вне слота; {@code false} — вне слота не трогать статус РК.
     */
    private boolean enabled;
}
