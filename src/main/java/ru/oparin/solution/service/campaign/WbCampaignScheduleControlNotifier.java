package ru.oparin.solution.service.campaign;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.oparin.solution.model.WbCampaignAutoBudgetSettings;
import ru.oparin.solution.model.WbCampaignStatus;
import ru.oparin.solution.repository.WbCampaignAutoBudgetSettingsRepository;
import ru.oparin.solution.repository.WbCampaignManagementStateRepository;

import java.util.concurrent.ConcurrentHashMap;

/**
 * Журнал и application-log для управления РК из планировщика: без спама при повторных тиках.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WbCampaignScheduleControlNotifier {

    /** Текст успешного запуска РК нашим биддером (расписание / UI биддера). */
    public static final String START_BY_SCHEDULE_MESSAGE = "РК запущена по расписанию";

    /** Текст обнаруженного запуска вне наших start-вызовов (кабинет WB и т.п.). */
    public static final String START_ON_EXTERNAL_RESOURCE_MESSAGE = "РК запущена на стороннем ресурсе";

    /** Сколько держим «ожидаемый наш старт», чтобы sync после start не писал сторонний запуск. */
    private static final long EXPECTED_START_TTL_MS = 5 * 60 * 1000L;

    private final WbCampaignChangeLogService changeLogService;
    private final WbCampaignBudgetTimelineService timelineService;
    private final WbCampaignAutoBudgetSettingsRepository autoBudgetRepository;
    private final WbCampaignManagementStateRepository managementStateRepository;

    /** Последняя категория сообщения в истории (ключ: cabinetId:advertId). */
    private final ConcurrentHashMap<String, String> lastHistoryCategory = new ConcurrentHashMap<>();

    /**
     * Причина паузы, сохранённая при постановке в очередь / правке слота —
     * чтобы после фактического pause на WB в журнале была не голая «РК остановлена».
     */
    private final ConcurrentHashMap<String, String> pendingPauseReason = new ConcurrentHashMap<>();

    /**
     * Дедлайн (epoch ms), до которого переход в ACTIVE считается нашим стартом, а не сторонним.
     */
    private final ConcurrentHashMap<String, Long> expectedStartUntilMs = new ConcurrentHashMap<>();

    /**
     * Запуск поставлен в очередь.
     */
    public void onStartEnqueued(Long advertId, Long cabinetId) {
        writeHistoryOnce(advertId, cabinetId, "start_enqueued", "Запуск РК поставлен в очередь");
    }

    /**
     * Запуск невозможен: на WB нет бюджета для старта.
     * Текст зависит от автопополнения: не предлагаем включать его, если оно уже работает.
     */
    public void onStartBlockedNoBudget(Long advertId, Long cabinetId) {
        writeHistoryOnce(advertId, cabinetId, "start_no_budget", noBudgetStartMessage(advertId));
    }

    /**
     * Подсказка пользователю: при включённом автопополнении не хватает денег на балансе кабинета.
     */
    private String noBudgetStartMessage(Long advertId) {
        if (isAutoTopUpConfigured(advertId)) {
            return "Запуск РК не выполнен: нет бюджета. Автопополнение включено — пополните баланс кабинета";
        }
        return "Запуск РК не выполнен: нет бюджета. Пополните бюджет кампании или включите автопополнение";
    }

    private boolean isAutoTopUpConfigured(Long advertId) {
        if (advertId == null) {
            return false;
        }
        return autoBudgetRepository.findById(advertId)
                .filter(WbCampaignAutoBudgetSettings::isEnabled)
                .filter(settings -> settings.getTopUpAmount() != null && settings.getThresholdRub() != null)
                .isPresent();
    }

    /**
     * Не удалось поставить запуск в очередь (прочая ошибка).
     */
    public void onStartFailed(Long advertId, Long cabinetId, String reason) {
        writeHistoryOnce(advertId, cabinetId, "start_error", "Запуск РК не выполнен: " + reason);
    }

    /**
     * Помечает, что сейчас идёт наш start: ближайший sync ACTIVE не писать как сторонний запуск.
     */
    public void rememberExpectedStart(Long advertId, Long cabinetId) {
        if (advertId == null || cabinetId == null) {
            return;
        }
        expectedStartUntilMs.put(
                historyKey(cabinetId, advertId),
                System.currentTimeMillis() + EXPECTED_START_TTL_MS
        );
    }

    /**
     * Фактический успешный запуск (после выполнения события в очереди или прямого вызова).
     */
    public void onStartSucceededOnWb(Long advertId, Long cabinetId) {
        String key = historyKey(cabinetId, advertId);
        lastHistoryCategory.remove(key);
        expectedStartUntilMs.remove(key);
        changeLogService.log(advertId, cabinetId, null, START_BY_SCHEDULE_MESSAGE);
        timelineService.recordStart(advertId, cabinetId);
        log.info("РК advertId={} cabinetId={}: {}", advertId, cabinetId, START_BY_SCHEDULE_MESSAGE);
    }

    /**
     * Sync увидел переход в ACTIVE без нашего start (кабинет WB / другой инструмент).
     * Пишет в историю только для РК с состоянием биддера; наш ожидаемый старт глушится.
     */
    public void onStartedDetectedOnWb(Long advertId, Long cabinetId) {
        if (advertId == null || cabinetId == null) {
            return;
        }
        if (consumeExpectedStart(cabinetId, advertId)) {
            log.debug(
                    "РК advertId={} cabinetId={}: ACTIVE после нашего start — сторонний запуск не пишем",
                    advertId,
                    cabinetId
            );
            return;
        }
        if (!managementStateRepository.existsById(advertId)) {
            return;
        }
        String key = historyKey(cabinetId, advertId);
        String category = "start_detected_external";
        String prev = lastHistoryCategory.put(key, category);
        if (category.equals(prev)) {
            log.debug(
                    "РК advertId={} cabinetId={}: сторонний запуск уже зафиксирован",
                    advertId,
                    cabinetId
            );
            return;
        }
        changeLogService.log(advertId, cabinetId, null, START_ON_EXTERNAL_RESOURCE_MESSAGE);
        timelineService.recordStart(advertId, cabinetId);
        log.info(
                "РК advertId={} cabinetId={}: {}",
                advertId,
                cabinetId,
                START_ON_EXTERNAL_RESOURCE_MESSAGE
        );
    }

    /**
     * Снимает флаг ожидаемого старта, если он ещё действует.
     *
     * @return {@code true}, если старт был помечен как наш
     */
    private boolean consumeExpectedStart(Long cabinetId, Long advertId) {
        String key = historyKey(cabinetId, advertId);
        Long untilMs = expectedStartUntilMs.remove(key);
        return untilMs != null && untilMs >= System.currentTimeMillis();
    }

    /**
     * Пауза поставлена в очередь.
     */
    public void onPauseEnqueued(Long advertId, Long cabinetId, String reason) {
        rememberPauseReason(advertId, cabinetId, reason);
        writeHistoryOnce(advertId, cabinetId, "pause_enqueued", reason + " — поставлено в очередь");
    }

    /**
     * Запоминает причину паузы до фактического успеха на WB (очередь / правка слота).
     */
    public void rememberPauseReason(Long advertId, Long cabinetId, String reason) {
        if (advertId == null || cabinetId == null || reason == null || reason.isBlank()) {
            return;
        }
        pendingPauseReason.put(historyKey(cabinetId, advertId), reason.trim());
    }

    /**
     * Не удалось поставить паузу в очередь (прочая ошибка).
     */
    public void onPauseFailed(Long advertId, Long cabinetId, String reason) {
        writeHistoryOnce(advertId, cabinetId, "pause_error", "Остановка РК не выполнена: " + reason);
    }

    /**
     * Фактическая успешная пауза (после выполнения события в очереди или прямого вызова).
     * Берёт причину из аргумента или из {@link #rememberPauseReason} / {@link #onPauseEnqueued}.
     */
    public void onPauseSucceededOnWb(Long advertId, Long cabinetId) {
        onPauseSucceededOnWb(advertId, cabinetId, null);
    }

    /**
     * Фактическая успешная пауза с явной причиной для журнала изменений.
     *
     * @param reason текст вида «РК остановлена: …» или краткая причина; {@code null} — из pending / «РК остановлена»
     */
    public void onPauseSucceededOnWb(Long advertId, Long cabinetId, String reason) {
        String key = historyKey(cabinetId, advertId);
        lastHistoryCategory.remove(key);
        String pending = pendingPauseReason.remove(key);
        String message = pauseSuccessMessage(reason != null && !reason.isBlank() ? reason : pending);
        changeLogService.log(advertId, cabinetId, null, message);
        timelineService.recordStop(advertId, cabinetId);
        log.info("РК advertId={} cabinetId={}: {}", advertId, cabinetId, message);
    }

    /**
     * Нормализует текст успешной паузы для журнала: всегда с префиксом «РК остановлена».
     */
    static String pauseSuccessMessage(String reason) {
        if (reason == null || reason.isBlank()) {
            return "РК остановлена";
        }
        String trimmed = reason.trim();
        if (trimmed.startsWith("РК остановлена")) {
            return trimmed;
        }
        return "РК остановлена: " + trimmed;
    }

    /**
     * На WB РК уже не активна, хотя в Clicki ещё числилась запущенной (пауза вне нашего pause).
     */
    public void onPausedDetectedOnWb(Long advertId, Long cabinetId, WbCampaignStatus wbStatus) {
        String statusLabel = wbStatus != null ? wbStatus.getDescription() : "неактивна";
        String key = historyKey(cabinetId, advertId);
        String category = "pause_detected_wb";
        String prev = lastHistoryCategory.put(key, category);
        if (category.equals(prev)) {
            log.debug("РК advertId={} cabinetId={}: пауза на WB уже зафиксирована", advertId, cabinetId);
            return;
        }
        changeLogService.log(
                advertId,
                cabinetId,
                null,
                "РК остановлена на стороне WB («" + statusLabel + "»)"
        );
        timelineService.recordStop(advertId, cabinetId);
        log.info(
                "РК advertId={} cabinetId={}: обнаружена пауза на WB (статус «{}»)",
                advertId,
                cabinetId,
                statusLabel
        );
    }

    private void writeHistoryOnce(Long advertId, Long cabinetId, String category, String message) {
        String key = historyKey(cabinetId, advertId);
        String prev = lastHistoryCategory.put(key, category);
        if (category.equals(prev)) {
            log.debug("РК advertId={} cabinetId={}: {} (повтор)", advertId, cabinetId, message);
            return;
        }
        changeLogService.log(advertId, cabinetId, null, message);
        log.info("РК advertId={} cabinetId={}: {}", advertId, cabinetId, message);
    }

    private static String historyKey(Long cabinetId, Long advertId) {
        return cabinetId + ":" + advertId;
    }
}
