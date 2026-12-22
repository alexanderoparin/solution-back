package ru.oparin.solution.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.oparin.solution.repository.WbAbTestVariantRepository;
import ru.oparin.solution.repository.WbArticleNoteFileRepository;
import ru.oparin.solution.repository.WbCampaignNoteFileRepository;
import ru.oparin.solution.service.abtest.WbAbTestService;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Очистка файлов в каталоге загрузок, на которые больше нет ссылок в БД.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UploadsCleanupService {

    private final WbArticleNoteFileRepository articleNoteFileRepository;
    private final WbCampaignNoteFileRepository campaignNoteFileRepository;
    private final WbAbTestVariantRepository abTestVariantRepository;

    @Value("${app.uploads.directory}")
    private String uploadsDirectory;

    @Value("${app.uploads.orphan-min-age-hours:1}")
    private int orphanMinAgeHours;

    /**
     * Удаляет с диска файлы из каталога загрузок, которых нет в {@code wb_article_note_files},
     * {@code campaign_note_files} и вариантах А/Б-тестов.
     * Для А/Б сохраняются и оригинал, и JPEG-превью {@code *.ui2.jpg}: у завершённого теста
     * оригинал может быть уже удалён.
     *
     * @return число удалённых файлов и суммарный освобождённый объём
     */
    public UploadsCleanupResult cleanupOrphanedFiles() {
        Path uploadsRoot = Paths.get(uploadsDirectory).toAbsolutePath().normalize();
        if (!Files.isDirectory(uploadsRoot)) {
            log.warn("Каталог загрузок не найден, очистка пропущена: {}", uploadsRoot);
            return UploadsCleanupResult.empty();
        }

        Set<String> referencedPaths = loadReferencedPaths();
        Instant modifiedBefore = Instant.now().minus(orphanMinAgeHours, ChronoUnit.HOURS);
        int deleted = 0;
        long freedBytes = 0L;

        try (Stream<Path> files = Files.list(uploadsRoot)) {
            for (Path filePath : files.filter(Files::isRegularFile).toList()) {
                Path normalizedPath = filePath.toAbsolutePath().normalize();
                if (!normalizedPath.startsWith(uploadsRoot)) {
                    log.warn("Пропущен файл вне каталога загрузок: {}", normalizedPath);
                    continue;
                }
                if (referencedPaths.contains(normalizedPath.toString())) {
                    continue;
                }
                if (!isOlderThan(normalizedPath, modifiedBefore)) {
                    continue;
                }
                long fileSize = readFileSize(normalizedPath);
                if (deleteFile(normalizedPath, fileSize)) {
                    deleted++;
                    freedBytes += fileSize;
                }
            }
        } catch (IOException e) {
            log.error("Ошибка при обходе каталога загрузок: {}", uploadsRoot, e);
        }

        return new UploadsCleanupResult(deleted, freedBytes);
    }

    private Set<String> loadReferencedPaths() {
        Set<String> referencedPaths = new HashSet<>();
        for (String filePath : articleNoteFileRepository.findAllFilePaths()) {
            referencedPaths.add(normalizeStoredPath(filePath));
        }
        for (String filePath : campaignNoteFileRepository.findAllFilePaths()) {
            referencedPaths.add(normalizeStoredPath(filePath));
        }
        Path uploadsRoot = Paths.get(uploadsDirectory).toAbsolutePath().normalize();
        for (String fileName : abTestVariantRepository.findAllStoredFileNames()) {
            if (fileName == null || fileName.isBlank()) {
                continue;
            }
            if (fileName.contains("..") || fileName.contains("/") || fileName.contains("\\")) {
                log.warn("Пропущено небезопасное имя файла А/Б при очистке загрузок: {}", fileName);
                continue;
            }
            Path original = uploadsRoot.resolve(fileName).normalize();
            if (!original.startsWith(uploadsRoot)) {
                log.warn("Пропущен путь А/Б вне каталога загрузок: {}", fileName);
                continue;
            }
            referencedPaths.add(original.toString());
            referencedPaths.add(original.resolveSibling(
                    original.getFileName().toString() + WbAbTestService.UI_PREVIEW_FILE_SUFFIX
            ).toString());
        }
        return referencedPaths;
    }

    private String normalizeStoredPath(String filePath) {
        return Paths.get(filePath).toAbsolutePath().normalize().toString();
    }

    private boolean isOlderThan(Path filePath, Instant modifiedBefore) {
        try {
            return Files.getLastModifiedTime(filePath).toInstant().isBefore(modifiedBefore);
        } catch (IOException e) {
            log.warn("Не удалось прочитать время изменения файла, пропускаем: {}", filePath, e);
            return false;
        }
    }

    private long readFileSize(Path filePath) {
        try {
            return Files.size(filePath);
        } catch (IOException e) {
            log.warn("Не удалось прочитать размер файла перед удалением: {}", filePath, e);
            return 0L;
        }
    }

    private boolean deleteFile(Path filePath, long fileSizeBytes) {
        try {
            Files.delete(filePath);
            log.info("Удалён осиротевший файл загрузок: {} ({} байт)", filePath, fileSizeBytes);
            return true;
        } catch (IOException e) {
            log.warn("Не удалось удалить осиротевший файл загрузок: {}", filePath, e);
            return false;
        }
    }
}
