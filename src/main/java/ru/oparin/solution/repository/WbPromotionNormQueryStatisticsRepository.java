package ru.oparin.solution.repository;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import ru.oparin.solution.model.WbPromotionNormQueryStatistics;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;

/**
 * Репозиторий статистики по поисковым кластерам рекламных кампаний.
 */
@Repository
public interface WbPromotionNormQueryStatisticsRepository
        extends JpaRepository<WbPromotionNormQueryStatistics, Long>, WbPromotionNormQueryStatisticsRepositoryCustom {

    @Modifying
    @Query("DELETE FROM WbPromotionNormQueryStatistics s WHERE s.campaign.advertId IN :campaignIds "
            + "AND s.date BETWEEN :dateFrom AND :dateTo")
    void deleteByCampaignAdvertIdInAndDateBetween(
            @Param("campaignIds") List<Long> campaignIds,
            @Param("dateFrom") LocalDate dateFrom,
            @Param("dateTo") LocalDate dateTo
    );

    /**
     * Удаляет статистику кластеров одной пары кампания+артикул за период.
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query("DELETE FROM WbPromotionNormQueryStatistics s WHERE s.campaign.advertId = :campaignId "
            + "AND s.nmId = :nmId AND s.date BETWEEN :dateFrom AND :dateTo")
    void deleteByCampaignAdvertIdAndNmIdAndDateBetween(
            @Param("campaignId") Long campaignId,
            @Param("nmId") Long nmId,
            @Param("dateFrom") LocalDate dateFrom,
            @Param("dateTo") LocalDate dateTo
    );

    void deleteByCampaign_AdvertId(Long advertId);

    void deleteByCampaign_AdvertIdIn(List<Long> advertIds);

    /**
     * Удаляет пачку строк со статистической датой строго раньше {@code cutoff}.
     *
     * @return число удалённых строк
     */
    @Modifying(clearAutomatically = true, flushAutomatically = true)
    @Query(value = """
            DELETE FROM wb_promotion_norm_query_statistics
            WHERE id IN (
                SELECT id FROM wb_promotion_norm_query_statistics
                WHERE date < :cutoff
                LIMIT :batchSize
            )
            """, nativeQuery = true)
    int deleteBatchByDateBefore(@Param("cutoff") LocalDate cutoff, @Param("batchSize") int batchSize);

    @Query("SELECT s.id FROM WbPromotionNormQueryStatistics s WHERE s.campaign.cabinet.id = :cabinetId")
    List<Long> findIdByCampaign_Cabinet_Id(@Param("cabinetId") Long cabinetId, Pageable pageable);

    @Query("SELECT MAX(s.updatedAt) FROM WbPromotionNormQueryStatistics s "
            + "WHERE s.campaign.advertId = :campaignId AND s.date BETWEEN :dateFrom AND :dateTo "
            + "AND (:nmId IS NULL OR s.nmId = :nmId)")
    LocalDateTime findMaxUpdatedAt(
            @Param("campaignId") Long campaignId,
            @Param("dateFrom") LocalDate dateFrom,
            @Param("dateTo") LocalDate dateTo,
            @Param("nmId") Long nmId
    );

    /**
     * Строки normquery по артикулу кабинета за период (для средней позиции).
     */
    @Query("SELECT s FROM WbPromotionNormQueryStatistics s "
            + "WHERE s.nmId = :nmId "
            + "AND s.campaign.cabinet.id = :cabinetId "
            + "AND s.date BETWEEN :dateFrom AND :dateTo "
            + "AND s.avgPos IS NOT NULL")
    List<WbPromotionNormQueryStatistics> findByCabinetIdAndNmIdAndDateBetweenWithAvgPos(
            @Param("cabinetId") Long cabinetId,
            @Param("nmId") Long nmId,
            @Param("dateFrom") LocalDate dateFrom,
            @Param("dateTo") LocalDate dateTo
    );

    interface NormQueryClusterAggregateRow {
        String getNormQuery();

        java.math.BigDecimal getAvgPos();

        Integer getClicks();

        Integer getAtbs();

        Integer getOrders();

        java.math.BigDecimal getSpend();

        java.math.BigDecimal getCpc();

        java.math.BigDecimal getCpo();
    }

    interface NormQueryClusterTotalsRow {
        java.math.BigDecimal getAvgPos();

        Integer getClicks();

        Integer getAtbs();

        Integer getOrders();

        java.math.BigDecimal getSpend();

        java.math.BigDecimal getCpc();

        java.math.BigDecimal getCpo();
    }
}
