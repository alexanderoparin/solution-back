package ru.oparin.solution.repository;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import ru.oparin.solution.model.OzonApiEvent;
import ru.oparin.solution.model.OzonApiEventStatus;
import ru.oparin.solution.model.OzonApiEventType;

import java.time.LocalDateTime;
import java.util.Collection;
import java.util.List;

public interface OzonApiEventRepository extends JpaRepository<OzonApiEvent, Long> {

    @Query(value = """
            SELECT DISTINCT ON (e.cabinet_id, e.event_type) e.id
              FROM solution.ozon_api_events e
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
            from OzonApiEvent e
            join fetch e.cabinet
            where e.id in :ids
            """)
    List<OzonApiEvent> findAllByIdInWithCabinet(@Param("ids") Collection<Long> ids);

    @Query("""
            select e
            from OzonApiEvent e
            where (:status is null or e.status = :status)
              and (:eventType is null or e.eventType = :eventType)
              and (:cabinetId is null or e.cabinet.id = :cabinetId)
            """)
    Page<OzonApiEvent> findAdminEvents(
            @Param("status") OzonApiEventStatus status,
            @Param("eventType") OzonApiEventType eventType,
            @Param("cabinetId") Long cabinetId,
            Pageable pageable
    );

    List<OzonApiEvent> findByStatus(OzonApiEventStatus status);

    long countByStatus(OzonApiEventStatus status);

    @Query("""
            select e.eventType, count(e)
              from OzonApiEvent e
             where (:status is null or e.status = :status)
             group by e.eventType
            """)
    List<Object[]> countGroupedByEventType(@Param("status") OzonApiEventStatus status);

    @Query("""
            select e.cabinet.id, c.name, count(e)
              from OzonApiEvent e
              join e.cabinet c
             where (:status is null or e.status = :status)
               and (:eventType is null or e.eventType = :eventType)
             group by e.cabinet.id, c.name
            """)
    List<Object[]> countGroupedByCabinetId(
            @Param("status") OzonApiEventStatus status,
            @Param("eventType") OzonApiEventType eventType
    );

    long deleteByStatusAndFinishedAtBefore(OzonApiEventStatus status, LocalDateTime finishedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update OzonApiEvent e
               set e.status = :toStatus,
                   e.nextAttemptAt = :now,
                   e.lastError = null,
                   e.finishedAt = null,
                   e.updatedAt = :now
             where e.status = :fromStatus
            """)
    int bulkRetryByStatus(
            @Param("fromStatus") OzonApiEventStatus fromStatus,
            @Param("toStatus") OzonApiEventStatus toStatus,
            @Param("now") LocalDateTime now
    );

    /**
     * Кандидаты на авто-retry: первый «финал», только кабинеты с валидным Ozon Seller ({@code is_valid = true}).
     */
    @Query(value = """
            SELECT e2.id
              FROM solution.ozon_api_events e2
             WHERE e2.status = 'FAILED_FINAL'
               AND e2.attempt_count <= e2.max_attempts
               AND EXISTS (
                    SELECT 1
                      FROM solution.cabinet_integrations ci
                     WHERE ci.cabinet_id = e2.cabinet_id
                       AND ci.integration_type = 'OZON_SELLER'
                       AND ci.is_valid IS TRUE
               )
             ORDER BY e2.finished_at ASC NULLS FIRST, e2.id ASC
             LIMIT :limit
            """, nativeQuery = true)
    List<Long> findEligibleFailedFinalIdsForAutoRetry(@Param("limit") int limit);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update OzonApiEvent e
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
            @Param("fromStatus") OzonApiEventStatus fromStatus,
            @Param("toStatus") OzonApiEventStatus toStatus,
            @Param("now") LocalDateTime now
    );

    boolean existsByDedupKeyAndStatusIn(String dedupKey, Collection<OzonApiEventStatus> statuses);

    /**
     * Есть ли активное событие указанного типа у кабинета.
     */
    boolean existsByCabinet_IdAndEventTypeAndStatusIn(
            Long cabinetId,
            OzonApiEventType eventType,
            Collection<OzonApiEventStatus> statuses
    );

    List<OzonApiEvent> findByStatusAndStartedAtBefore(OzonApiEventStatus status, LocalDateTime startedAt);

    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("""
            update OzonApiEvent e
               set e.status = :runningStatus,
                   e.startedAt = :now,
                   e.updatedAt = :now
             where e.id = :eventId
               and e.status in :fromStatuses
               and not exists (
                     select 1
                       from OzonApiEvent r
                      where r.cabinet.id = :cabinetId
                        and r.eventType = :eventType
                        and r.status = :runningStatus
                        and r.id <> :eventId
                 )
            """)
    int tryMarkRunning(
            @Param("eventId") Long eventId,
            @Param("cabinetId") Long cabinetId,
            @Param("eventType") OzonApiEventType eventType,
            @Param("fromStatuses") Collection<OzonApiEventStatus> fromStatuses,
            @Param("runningStatus") OzonApiEventStatus runningStatus,
            @Param("now") LocalDateTime now
    );

    @Query("SELECT e.id FROM OzonApiEvent e WHERE e.cabinet.id = :cabinetId")
    List<Long> findIdByCabinet_Id(@Param("cabinetId") Long cabinetId, Pageable pageable);
}
