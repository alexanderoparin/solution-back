package ru.oparin.solution.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import ru.oparin.solution.model.WbApiEvent;
import ru.oparin.solution.model.WbApiEventStatus;
import ru.oparin.solution.model.WbApiEventType;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface WbApiEventRepository extends JpaRepository<WbApiEvent, Long> {

    /**
     * Fair-poll: по одному due-событию на пару (cabinet_id, event_type).
     * Внутри пары — максимальный priority, затем ближайший next_attempt_at, затем меньший id.
     */
    @Query(value = """
            SELECT DISTINCT ON (e.cabinet_id, e.event_type) e.id
              FROM solution.wb_api_events e
             WHERE e.status IN (:statuses)
               AND e.next_attempt_at <= :now
             ORDER BY e.cabinet_id, e.event_type, e.priority DESC, e.next_attempt_at ASC, e.id ASC
            """, nativeQuery = true)
    List<Long> findReadyEventIdsOnePerCabinetAndType(
            @Param("statuses") Collection<String> statuses,
            @Param("now") LocalDateTime now
    );

    @Query("""
            select e
            from WbApiEvent e
            join fetch e.cabinet
            where e.id in :ids
            """)
    List<WbApiEvent> findAllByIdInWithCabinet(@Param("ids") Collection<Long> ids);

    @Query("""
            select e
            from WbApiEvent e
            where (:status is null or e.status = :status)
              and (:eventType is null or e.eventType = :eventType)
              and (:cabinetId is null or e.cabinet.id = :cabinetId)
            """)
    Page<WbApiEvent> findAdminEvents(
            @Param("status") WbApiEventStatus status,
            @Param("eventType") WbApiEventType eventType,
            @Param("cabinetId") Long cabinetId,
            Pageable pageable
    );

    boolean existsByDedupKeyAndStatusIn(String dedupKey, Collection<WbApiEventStatus> statuses);

    boolean existsByCabinet_IdAndEventTypeAndStatusIn(Long cabinetId, WbApiEventType eventType, Collection<WbApiEventStatus> statuses);

    @Query("""
            select case when count(e) > 0 then true else false end
              from WbApiEvent e
             where e.cabinet.id = :cabinetId
               and e.eventType in :eventTypes
               and e.status in :statuses
               and (:excludeEventId is null or e.id <> :excludeEventId)
            """)
    boolean existsByCabinet_IdAndEventTypeInAndStatusInExcludingEventId(
            @Param("cabinetId") Long cabinetId,
            @Param("eventTypes") Collection<WbApiEventType> eventTypes,
            @Param("statuses") Collection<WbApiEventStatus> statuses,
            @Param("excludeEventId") Long excludeEventId
    );

    List<WbApiEvent> findByStatusAndStartedAtBefore(WbApiEventStatus status, LocalDateTime startedAt);

    List<WbApiEvent> findByStatus(WbApiEventStatus status);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update WbApiEvent e
               set e.status = :runningStatus,
                   e.startedAt = :now,
                   e.updatedAt = :now
             where e.id = :eventId
               and e.status in :fromStatuses
               and not exists (
                     select 1
                       from WbApiEvent r
                      where r.cabinet.id = :cabinetId
                        and r.eventType = :eventType
                        and r.status = :runningStatus
                        and r.id <> :eventId
                 )
            """)
    int tryMarkRunning(
            @Param("eventId") Long eventId,
            @Param("cabinetId") Long cabinetId,
            @Param("eventType") WbApiEventType eventType,
            @Param("fromStatuses") Collection<WbApiEventStatus> fromStatuses,
            @Param("runningStatus") WbApiEventStatus runningStatus,
            @Param("now") LocalDateTime now
    );

    long deleteByStatusAndFinishedAtBefore(WbApiEventStatus status, LocalDateTime finishedAt);

    long countByStatus(WbApiEventStatus status);

    /**
     * Массовая отмена активных событий кабинета (очередь при мёртвом токене).
     *
     * @return число обновлённых строк
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update WbApiEvent e
               set e.status = :cancelledStatus,
                   e.lastError = :reason,
                   e.finishedAt = :now,
                   e.updatedAt = :now,
                   e.startedAt = null
             where e.cabinet.id = :cabinetId
               and e.status in :activeStatuses
               and (:excludeEventId is null or e.id <> :excludeEventId)
            """)
    int cancelActiveForCabinet(
            @Param("cabinetId") Long cabinetId,
            @Param("activeStatuses") Collection<WbApiEventStatus> activeStatuses,
            @Param("cancelledStatus") WbApiEventStatus cancelledStatus,
            @Param("reason") String reason,
            @Param("now") LocalDateTime now,
            @Param("excludeEventId") Long excludeEventId
    );

    @Query("""
            select e.eventType, count(e)
              from WbApiEvent e
             where (:status is null or e.status = :status)
             group by e.eventType
            """)
    List<Object[]> countGroupedByEventType(@Param("status") WbApiEventStatus status);

    @Query("""
            select e.cabinet.id, c.name, count(e)
              from WbApiEvent e
              join e.cabinet c
             where (:status is null or e.status = :status)
               and (:eventType is null or e.eventType = :eventType)
             group by e.cabinet.id, c.name
            """)
    List<Object[]> countGroupedByCabinetId(
            @Param("status") WbApiEventStatus status,
            @Param("eventType") WbApiEventType eventType
    );

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update WbApiEvent e
               set e.status = :toStatus,
                   e.nextAttemptAt = :now,
                   e.lastError = null,
                   e.finishedAt = null,
                   e.updatedAt = :now
             where e.status = :fromStatus
            """)
    int bulkRetryByStatus(
            @Param("fromStatus") WbApiEventStatus fromStatus,
            @Param("toStatus") WbApiEventStatus toStatus,
            @Param("now") LocalDateTime now
    );

    /**
     * Кандидаты на авто-retry: первый «финал» ({@code attempt_count <= max_attempts}),
     * только кабинеты с явно валидным WB-токеном ({@code is_valid = true}).
     */
    @Query(value = """
            SELECT e2.id
              FROM solution.wb_api_events e2
             WHERE e2.status = 'FAILED_FINAL'
               AND e2.attempt_count <= e2.max_attempts
               AND EXISTS (
                    SELECT 1
                      FROM solution.cabinet_integrations ci
                     WHERE ci.cabinet_id = e2.cabinet_id
                       AND ci.integration_type = 'WB_API'
                       AND ci.is_valid IS TRUE
               )
             ORDER BY e2.finished_at ASC NULLS FIRST, e2.id ASC
             LIMIT :limit
            """, nativeQuery = true)
    List<Long> findEligibleFailedFinalIdsForAutoRetry(@Param("limit") int limit);

    /**
     * Переводит выбранные FAILED_FINAL в CREATED для немедленного повтора.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update WbApiEvent e
               set e.status = :toStatus,
                   e.nextAttemptAt = :now,
                   e.lastError = null,
                   e.finishedAt = null,
                   e.updatedAt = :now
             where e.id in :ids
               and e.status = :fromStatus
            """)
    int bulkRetryByIds(
            @Param("ids") Collection<Long> ids,
            @Param("fromStatus") WbApiEventStatus fromStatus,
            @Param("toStatus") WbApiEventStatus toStatus,
            @Param("now") LocalDateTime now
    );

    @Query("""
            select case when count(e) > 0 then true else false end
              from WbApiEvent e
             where e.cabinet.id = :cabinetId
               and e.eventType = :eventType
               and e.status in :statuses
               and e.dedupKey like concat(:prefix, '%')
            """)
    boolean existsByCabinet_IdAndEventTypeAndStatusInAndDedupKeyPrefix(
            @Param("cabinetId") Long cabinetId,
            @Param("eventType") WbApiEventType eventType,
            @Param("statuses") Collection<WbApiEventStatus> statuses,
            @Param("prefix") String prefix
    );

    @Query("""
            select case when count(e) > 0 then true else false end
              from WbApiEvent e
             where e.cabinet.id = :cabinetId
               and e.eventType = :eventType
               and e.status in :statuses
               and e.dedupKey like concat(:prefix, '%')
               and e.id <> :excludeEventId
            """)
    boolean existsOtherByCabinet_IdAndEventTypeAndStatusInAndDedupKeyPrefix(
            @Param("cabinetId") Long cabinetId,
            @Param("eventType") WbApiEventType eventType,
            @Param("statuses") Collection<WbApiEventStatus> statuses,
            @Param("prefix") String prefix,
            @Param("excludeEventId") Long excludeEventId
    );
}
