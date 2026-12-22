package ru.oparin.solution.service.abtest;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import ru.oparin.solution.model.WbAbTest;
import ru.oparin.solution.model.WbAbTestStatus;
import ru.oparin.solution.model.WbAbTestVariant;
import ru.oparin.solution.repository.WbAbTestRepository;
import ru.oparin.solution.repository.WbAbTestVariantRepository;
import ru.oparin.solution.util.ByteSizeFormat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * Для успешно завершённых А/Б-тестов оставляет JPEG-превью и удаляет оригинал.
 * Тесты с {@code failedAtStart} не трогает: их можно перезапустить, оригинал ещё нужен для WB.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WbAbTestPhotoArchiveService {

    private final WbAbTestRepository abTestRepository;
    private final WbAbTestVariantRepository abTestVariantRepository;
    private final WbAbTestService abTestService;

    @Value("${app.ab-test.compact-finished-uploads:true}")
    private boolean compactEnabled;

    /**
     * Архивирует фото одного теста, если он уже {@code DISABLED} и старт был успешным.
     *
     * @param testId идентификатор теста
     * @return итог по вариантам этого теста
     */
    public WbAbTestPhotoArchiveResult compactFinishedTest(Long testId) {
        if (!compactEnabled || testId == null) {
            return WbAbTestPhotoArchiveResult.empty();
        }
        WbAbTest test = abTestRepository.findById(testId).orElse(null);
        if (test == null) {
            log.warn("Архивация фото А/Б: тест не найден, testId={}", testId);
            return WbAbTestPhotoArchiveResult.empty();
        }
        if (!canCompact(test)) {
            return WbAbTestPhotoArchiveResult.empty();
        }
        return compactTest(test);
    }

    /**
     * Догоняет уже завершённые тесты, у которых оригинал ещё лежит на диске.
     *
     * @return суммарный итог
     */
    public WbAbTestPhotoArchiveResult compactExistingFinishedTests() {
        if (!compactEnabled) {
            return WbAbTestPhotoArchiveResult.empty();
        }
        List<WbAbTest> tests = abTestRepository.findByStatusAndFailedAtStart(WbAbTestStatus.DISABLED, false);
        int testsProcessed = 0;
        int originalsDeleted = 0;
        int skipped = 0;
        long freedBytes = 0L;
        for (WbAbTest test : tests) {
            WbAbTestPhotoArchiveResult one = compactTest(test);
            testsProcessed += one.testsProcessed();
            originalsDeleted += one.originalsDeleted();
            skipped += one.skipped();
            freedBytes += one.freedBytes();
        }
        return new WbAbTestPhotoArchiveResult(testsProcessed, originalsDeleted, skipped, freedBytes);
    }

    /**
     * {@code true}, если тест завершён успешно и оригиналы больше не нужны для ротации и перезапуска.
     */
    boolean canCompact(WbAbTest test) {
        return test != null
                && test.getStatus() == WbAbTestStatus.DISABLED
                && !Boolean.TRUE.equals(test.getFailedAtStart());
    }

    private WbAbTestPhotoArchiveResult compactTest(WbAbTest test) {
        WbAbTest fresh = abTestRepository.findById(test.getId()).orElse(null);
        if (!canCompact(fresh)) {
            return WbAbTestPhotoArchiveResult.empty();
        }
        List<WbAbTestVariant> variants = abTestVariantRepository.findByAbTestIdOrderBySortOrderAsc(fresh.getId());
        int deleted = 0;
        int skipped = 0;
        long freedBytes = 0L;
        for (WbAbTestVariant variant : variants) {
            CompactVariantResult one = compactVariant(fresh.getId(), variant);
            if (one.deleted()) {
                deleted++;
                freedBytes += one.freedBytes();
            } else if (one.skipped()) {
                skipped++;
            }
        }
        if (deleted > 0) {
            log.info(
                    "Архивация фото А/Б: testId={}, удалено оригиналов={}, освобождено={}, пропущено={}",
                    fresh.getId(),
                    deleted,
                    ByteSizeFormat.format(freedBytes),
                    skipped
            );
        }
        return new WbAbTestPhotoArchiveResult(1, deleted, skipped, freedBytes);
    }

    /**
     * Перед удалением оригинала ещё раз проверяет, что тест всё ещё можно архивировать.
     */
    private boolean stillCompactable(Long testId) {
        WbAbTest fresh = abTestRepository.findById(testId).orElse(null);
        return canCompact(fresh);
    }

    private CompactVariantResult compactVariant(Long testId, WbAbTestVariant variant) {
        String storedFileName = variant.getStoredFileName();
        if (storedFileName == null || storedFileName.isBlank()) {
            return CompactVariantResult.noop();
        }
        Path original;
        Path expectedPreview;
        try {
            original = abTestService.resolveStoredUploadPath(storedFileName);
            expectedPreview = abTestService.uiPreviewPath(original);
        } catch (IllegalArgumentException e) {
            log.warn(
                    "Архивация фото А/Б: пропуск варианта из-за пути, testId={}, variantId={}, причина={}",
                    testId,
                    variant.getId(),
                    e.getMessage()
            );
            return CompactVariantResult.skip();
        }

        if (!Files.isRegularFile(original)) {
            return CompactVariantResult.noop();
        }

        Path preview = abTestService.ensureUiPreviewJpeg(original);
        if (!isReadyPreview(preview, expectedPreview)) {
            log.warn(
                    "Архивация фото А/Б: превью не готово, оригинал оставлен, testId={}, variantId={}, file={}",
                    testId,
                    variant.getId(),
                    storedFileName
            );
            return CompactVariantResult.skip();
        }

        if (!stillCompactable(testId)) {
            log.warn("Архивация фото А/Б: тест больше нельзя архивировать, оригинал оставлен, testId={}", testId);
            return CompactVariantResult.skip();
        }

        long originalSize = readSize(original);
        try {
            Files.deleteIfExists(original);
        } catch (IOException e) {
            log.warn(
                    "Архивация фото А/Б: не удалось удалить оригинал, testId={}, variantId={}, file={}, причина={}",
                    testId,
                    variant.getId(),
                    storedFileName,
                    e.getMessage()
            );
            return CompactVariantResult.skip();
        }
        if (Files.isRegularFile(original)) {
            log.warn(
                    "Архивация фото А/Б: оригинал остался на диске, testId={}, variantId={}, file={}",
                    testId,
                    variant.getId(),
                    storedFileName
            );
            return CompactVariantResult.skip();
        }
        if (!isReadyPreview(expectedPreview, expectedPreview)) {
            log.error(
                    "Архивация фото А/Б: после удаления оригинала нет превью, testId={}, variantId={}, file={}",
                    testId,
                    variant.getId(),
                    storedFileName
            );
            return CompactVariantResult.skip();
        }
        return CompactVariantResult.deleted(originalSize);
    }

    private boolean isReadyPreview(Path preview, Path expectedPreview) {
        if (preview == null || expectedPreview == null) {
            return false;
        }
        Path normalizedPreview = preview.toAbsolutePath().normalize();
        Path normalizedExpected = expectedPreview.toAbsolutePath().normalize();
        if (!normalizedPreview.equals(normalizedExpected)) {
            return false;
        }
        try {
            return Files.isRegularFile(normalizedPreview) && Files.size(normalizedPreview) > 0;
        } catch (IOException e) {
            return false;
        }
    }

    private long readSize(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
        }
    }

    private record CompactVariantResult(boolean deleted, boolean skipped, long freedBytes) {
        static CompactVariantResult deleted(long freedBytes) {
            return new CompactVariantResult(true, false, freedBytes);
        }

        static CompactVariantResult skip() {
            return new CompactVariantResult(false, true, 0L);
        }

        static CompactVariantResult noop() {
            return new CompactVariantResult(false, false, 0L);
        }
    }
}
