package ru.oparin.solution.repository;

import org.springframework.data.jpa.repository.JpaRepository;
import ru.oparin.solution.model.WbAbTestRotationLog;

import java.util.List;

/**
 * Репозиторий журнала ротаций А/Б-теста.
 */
public interface WbAbTestRotationLogRepository extends JpaRepository<WbAbTestRotationLog, Long> {

    List<WbAbTestRotationLog> findByAbTestIdOrderBySwitchedAtDesc(Long abTestId);

    /**
     * Последняя запись ротации/завершения теста (для восстановления причины у старых DISABLED).
     */
    java.util.Optional<WbAbTestRotationLog> findFirstByAbTestIdOrderBySwitchedAtDesc(Long abTestId);
}
