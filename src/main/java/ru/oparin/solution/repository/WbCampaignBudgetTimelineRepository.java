package ru.oparin.solution.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import ru.oparin.solution.model.WbCampaignBudgetTimeline;
import ru.oparin.solution.model.WbCampaignBudgetTimelineEventType;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

public interface WbCampaignBudgetTimelineRepository extends JpaRepository<WbCampaignBudgetTimeline, Long> {

    /**
     * Удаляет пачку точек графика бюджета со временем строго раньше {@code cutoff}.
     *
     * @return число удалённых строк
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            DELETE FROM wb_campaign_budget_timeline
            WHERE id IN (
                SELECT id FROM wb_campaign_budget_timeline
                WHERE recorded_at < :cutoff
                LIMIT :batchSize
            )
            """, nativeQuery = true)
    int deleteBatchByRecordedAtBefore(@Param("cutoff") LocalDateTime cutoff, @Param("batchSize") int batchSize);

    List<WbCampaignBudgetTimeline> findByCampaignIdAndCabinetIdAndRecordedAtBetweenOrderByRecordedAtAsc(
            Long campaignId, Long cabinetId, LocalDateTime from, LocalDateTime to);

    Optional<WbCampaignBudgetTimeline> findFirstByCampaignIdAndCabinetIdAndEventTypeInOrderByRecordedAtDesc(
            Long campaignId, Long cabinetId, List<WbCampaignBudgetTimelineEventType> eventTypes);

    /**
     * Последние события указанных типов строго до {@code before} (для якоря бюджета на левой границе графика).
     */
    List<WbCampaignBudgetTimeline> findByCampaignIdAndCabinetIdAndRecordedAtBeforeAndEventTypeInOrderByRecordedAtDesc(
            Long campaignId,
            Long cabinetId,
            LocalDateTime before,
            Collection<WbCampaignBudgetTimelineEventType> eventTypes,
            Pageable pageable);

    /** Последнее START/STOP до момента (активность РК на левой границе окна). */
    Optional<WbCampaignBudgetTimeline> findFirstByCampaignIdAndCabinetIdAndRecordedAtBeforeAndEventTypeInOrderByRecordedAtDesc(
            Long campaignId,
            Long cabinetId,
            LocalDateTime before,
            Collection<WbCampaignBudgetTimelineEventType> eventTypes);
}
