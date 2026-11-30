package ru.oparin.solution.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.stereotype.Repository;
import ru.oparin.solution.model.WbWarehouse;

import java.util.List;
import java.util.Optional;

/**
 * Репозиторий для работы со складами WB.
 */
@Repository
public interface WbWarehouseRepository extends JpaRepository<WbWarehouse, Integer> {

    /**
     * Находит склад по ID.
     */
    Optional<WbWarehouse> findById(Integer id);

    /**
     * Находит все склады, отсортированные по ID.
     */
    List<WbWarehouse> findAllByOrderByIdAsc();

    /**
     * Максимальный номер N в именах вида «Неизвестный склад N» (заглушки под неизвестные id из остатков).
     */
    @Query(value = """
            SELECT COALESCE(MAX(CAST(substring(name FROM 'Неизвестный склад ([0-9]+)') AS integer)), 0)
            FROM solution.wb_warehouses
            WHERE name ~ '^Неизвестный склад [0-9]+$'
            """, nativeQuery = true)
    int findMaxUnknownWarehouseNumber();
}

