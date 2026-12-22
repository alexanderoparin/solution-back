package ru.oparin.solution.scheduler;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import ru.oparin.solution.service.abtest.WbAbTestPhotoArchiveResult;
import ru.oparin.solution.service.abtest.WbAbTestPhotoArchiveService;

/**
 * Догоняет архивацию фото уже завершённых А/Б-тестов.
 * Нужен для старых тестов и на случай, если компакт сразу после финиша не удался.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class WbAbTestPhotoArchiveScheduler {

    private static final long BYTES_IN_MIB = 1024L * 1024L;

    private final WbAbTestPhotoArchiveService photoArchiveService;

    @Value("${app.ab-test.compact-finished-uploads:true}")
    private boolean compactEnabled;

    /**
     * Через 3 минуты после старта и далее каждые 6 часов удаляет оригиналы завершённых тестов.
     */
    @Scheduled(initialDelay = 180_000, fixedDelay = 21_600_000)
    @SchedulerLock(name = "abTestPhotoArchive", lockAtLeastFor = "PT30S", lockAtMostFor = "PT2H")
    public void compactFinishedUploads() {
        if (!compactEnabled) {
            return;
        }
        WbAbTestPhotoArchiveResult result = photoArchiveService.compactExistingFinishedTests();
        if (result.originalsDeleted() > 0 || result.skipped() > 0) {
            log.info(
                    "Архивация фото завершённых А/Б: тестов={}, удалено оригиналов={}, пропущено={}, освобождено={} МБ",
                    result.testsProcessed(),
                    result.originalsDeleted(),
                    result.skipped(),
                    formatMb(result.freedBytes())
            );
        }
    }

    private static String formatMb(long bytes) {
        return String.format(java.util.Locale.ROOT, "%.2f", bytes / (double) BYTES_IN_MIB);
    }
}
