package ru.oparin.solution.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import ru.oparin.solution.dto.analytics.CampaignControlEnqueueResponse;
import ru.oparin.solution.dto.analytics.ScheduleControlAttemptResult;
import ru.oparin.solution.exception.WbApiUnauthorizedScopeException;
import ru.oparin.solution.model.*;
import ru.oparin.solution.repository.WbPromotionCampaignRepository;
import ru.oparin.solution.service.campaign.WbCampaignScheduleControlNotifier;
import ru.oparin.solution.service.campaign.WbCampaignStartBudgetGuard;
import ru.oparin.solution.service.events.WbApiEventService;
import ru.oparin.solution.service.events.WbEventRateLimitService;
import ru.oparin.solution.service.sync.WbPromotionCampaignSyncService;
import ru.oparin.solution.service.wb.WbPromotionApiClient;

import java.util.List;
import java.util.Set;

/**
 * Постановка в очередь управления рекламными кампаниями (запуск / пауза) с учётом лимитов WB API.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WbPromotionCampaignControlService {

    public static final String TRIGGER_UI_START = "BIDDER_UI_START";
    public static final String TRIGGER_UI_PAUSE = "BIDDER_UI_PAUSE";
    public static final String TRIGGER_SCHEDULE_START = "BIDDER_SCHEDULE_START";
    public static final String TRIGGER_SCHEDULE_PAUSE = "BIDDER_SCHEDULE_PAUSE";

    private static final Set<WbCampaignStatus> START_ALLOWED = Set.of(
            WbCampaignStatus.READY_TO_START,
            WbCampaignStatus.PAUSED
    );
    private static final Set<WbCampaignStatus> PAUSE_ALLOWED = Set.of(WbCampaignStatus.ACTIVE);

    private final WbPromotionCampaignRepository campaignRepository;
    private final WbApiEventService wbApiEventService;
    private final WbEventRateLimitService rateLimitService;
    private final WbPromotionCampaignControlWriteService promotionControlWriteService;
    private final WbPromotionApiClient promotionApiClient;
    private final WbPromotionCampaignSyncService promotionCampaignSyncService;
    private final CabinetIntegrationMirrorService cabinetIntegrationMirrorService;
    private final WbCampaignScheduleControlNotifier scheduleControlNotifier;

    /**
     * Ставит в очередь запуск кампании (ручное управление / UI).
     *
     * @throws CampaignControlRateLimitException если лимит WB API не позволяет запрос сейчас
     * @throws IllegalArgumentException если кампания не найдена или статус не допускает запуск
     */
    public CampaignControlEnqueueResponse enqueueStart(Cabinet cabinet, Long advertId) {
        return enqueueStart(cabinet, advertId, TRIGGER_UI_START, true);
    }

    /**
     * Постановка запуска из планировщика: rate-limit соблюдается при исполнении в {@code WbApiEventDispatcher}.
     */
    public CampaignControlEnqueueResponse enqueueStartFromSchedule(Cabinet cabinet, Long advertId) {
        return enqueueStart(cabinet, advertId, TRIGGER_SCHEDULE_START, false);
    }

    /**
     * Запуск по расписанию: для персонального токена — сразу HTTP к WB; при неуспехе — событие в очередь.
     */
    public ScheduleControlAttemptResult attemptStartFromSchedule(Cabinet cabinet, Long advertId) {
        try {
            validateApiKey(cabinet);
            promotionControlWriteService.ensureControlAllowed(cabinet);
            WbPromotionCampaign campaign = findCampaignOrThrow(cabinet.getId(), advertId);
            validateStatusForStart(campaign);
        } catch (IllegalArgumentException e) {
            return ScheduleControlAttemptResult.failed(e.getMessage());
        }
        if (!usesDirectScheduleControl(cabinet)) {
            return toScheduleResult(enqueueStart(cabinet, advertId, TRIGGER_SCHEDULE_START, false));
        }
        try {
            applyStartOnWb(cabinet, advertId);
            WbPromotionCampaign afterStart = findCampaignOrThrow(cabinet.getId(), advertId);
            if (afterStart.getStatus() != WbCampaignStatus.ACTIVE) {
                // WB часто ещё секунды держит «Пауза» после успешного start — это не «нет бюджета».
                log.info(
                        "После start РК advertId={} статус на WB={}, ждём подтверждения на следующем тике",
                        advertId,
                        afterStart.getStatus()
                );
                return ScheduleControlAttemptResult.pendingActivation(
                        "Статус на WB после start: " + afterStart.getStatus());
            }
            return ScheduleControlAttemptResult.directSuccess();
        } catch (WbApiUnauthorizedScopeException e) {
            return handleUnauthorizedForSchedule(cabinet, e);
        } catch (Exception e) {
            if (WbCampaignStartBudgetGuard.isNoBudgetToStartError(e.getMessage())) {
                return ScheduleControlAttemptResult.failed(WbCampaignStartBudgetGuard.NO_BUDGET_USER_MESSAGE);
            }
            if (WbPromotionCampaignControlWriteService.isReadOnlyTokenError(e)) {
                promotionControlWriteService.recordReadOnlyTokenBlock(cabinet.getId());
                return ScheduleControlAttemptResult.failed(WbPromotionCampaignControlWriteService.READ_ONLY_USER_MESSAGE);
            }
            log.debug("Прямой запуск по расписанию advertId={} не удался, очередь: {}", advertId, e.getMessage());
            return toScheduleResult(enqueueStart(cabinet, advertId, TRIGGER_SCHEDULE_START, false));
        }
    }

    private CampaignControlEnqueueResponse enqueueStart(
            Cabinet cabinet,
            Long advertId,
            String triggerSource,
            boolean checkRateLimitBeforeEnqueue
    ) {
        validateApiKey(cabinet);
        promotionControlWriteService.ensureControlAllowed(cabinet);
        WbPromotionCampaign campaign = findCampaignOrThrow(cabinet.getId(), advertId);
        validateStatusForStart(campaign);
        if (checkRateLimitBeforeEnqueue) {
            checkRateLimit(cabinet, WbApiEventType.PROMOTION_CAMPAIGN_START);
        }
        Long eventId = wbApiEventService.enqueueWbPromotionCampaignStart(cabinet.getId(), advertId, triggerSource);
        if (eventId == null) {
            return new CampaignControlEnqueueResponse(
                    false, null, "Запуск этой кампании уже выполняется или ожидает в очереди");
        }
        return new CampaignControlEnqueueResponse(true, eventId, "Запуск кампании поставлен в очередь");
    }

    /**
     * Ставит в очередь паузу кампании (ручное управление).
     *
     * @throws CampaignControlRateLimitException если лимит WB API не позволяет запрос сейчас
     * @throws IllegalArgumentException если кампания не найдена или статус не допускает паузу
     */
    public CampaignControlEnqueueResponse enqueuePause(Cabinet cabinet, Long advertId) {
        return enqueuePause(cabinet, advertId, TRIGGER_UI_PAUSE, true);
    }

    /**
     * Постановка паузы из планировщика — rate-limit на исполнении в очереди WB.
     */
    public CampaignControlEnqueueResponse enqueuePauseFromSchedule(Cabinet cabinet, Long advertId) {
        return enqueuePause(cabinet, advertId, TRIGGER_SCHEDULE_PAUSE, false);
    }

    /**
     * Пауза по расписанию: для персонального токена — сразу HTTP к WB; при неуспехе — событие в очередь.
     * {@code Status Unchanged} от WB считается успехом: цель «не активна» уже достигнута.
     */
    public ScheduleControlAttemptResult attemptPauseFromSchedule(Cabinet cabinet, Long advertId) {
        try {
            validateApiKey(cabinet);
            promotionControlWriteService.ensureControlAllowed(cabinet);
            WbPromotionCampaign campaign = findCampaignOrThrow(cabinet.getId(), advertId);
            validateStatusForPause(campaign);
        } catch (IllegalArgumentException e) {
            return ScheduleControlAttemptResult.failed(e.getMessage());
        }
        if (!usesDirectScheduleControl(cabinet)) {
            return toScheduleResult(enqueuePause(cabinet, advertId, TRIGGER_SCHEDULE_PAUSE, false));
        }
        try {
            applyPauseOnWb(cabinet, advertId);
            return ScheduleControlAttemptResult.directSuccess();
        } catch (WbApiUnauthorizedScopeException e) {
            return handleUnauthorizedForSchedule(cabinet, e);
        } catch (Exception e) {
            if (WbPromotionCampaignControlWriteService.isReadOnlyTokenError(e)) {
                promotionControlWriteService.recordReadOnlyTokenBlock(cabinet.getId());
                return ScheduleControlAttemptResult.failed(WbPromotionCampaignControlWriteService.READ_ONLY_USER_MESSAGE);
            }
            if (isStatusUnchangedError(e.getMessage())) {
                log.info(
                        "Пауза по расписанию advertId={}: Status Unchanged на WB — синхронизируем статус",
                        advertId
                );
                try {
                    reconcileCampaignStatusFromWb(cabinet, advertId);
                    return ScheduleControlAttemptResult.directSuccess();
                } catch (Exception syncError) {
                    log.warn(
                            "Status Unchanged advertId={}, но синхронизация статуса не удалась: {}",
                            advertId,
                            syncError.getMessage()
                    );
                    return ScheduleControlAttemptResult.failed(
                            "Status Unchanged на WB, не удалось обновить статус: " + syncError.getMessage());
                }
            }
            log.debug("Прямая пауза по расписанию advertId={} не удалась, очередь: {}", advertId, e.getMessage());
            return toScheduleResult(enqueuePause(cabinet, advertId, TRIGGER_SCHEDULE_PAUSE, false));
        }
    }

    /**
     * WB вернул «Status Unchanged»: смена статуса в текущем состоянии невозможна
     * (обычно РК уже не ACTIVE). Для паузы это целевое состояние.
     */
    public static boolean isStatusUnchangedError(String message) {
        if (message == null || message.isBlank()) {
            return false;
        }
        return message.contains("Status Unchanged");
    }

    /**
     * Подтягивает актуальный статус РК с WB после Status Unchanged / рассинхрона.
     */
    public void reconcileCampaignStatusFromWb(Cabinet cabinet, Long advertId) {
        promotionCampaignSyncService.loadAndSaveAdvertsBatch(
                cabinet, cabinet.getApiKey(), List.of(advertId));
        promotionControlWriteService.clearBlock(cabinet.getId());
    }

    private CampaignControlEnqueueResponse enqueuePause(
            Cabinet cabinet,
            Long advertId,
            String triggerSource,
            boolean checkRateLimitBeforeEnqueue
    ) {
        validateApiKey(cabinet);
        promotionControlWriteService.ensureControlAllowed(cabinet);
        WbPromotionCampaign campaign = findCampaignOrThrow(cabinet.getId(), advertId);
        validateStatusForPause(campaign);
        if (checkRateLimitBeforeEnqueue) {
            checkRateLimit(cabinet, WbApiEventType.PROMOTION_CAMPAIGN_PAUSE);
        }
        Long eventId = wbApiEventService.enqueueWbPromotionCampaignPause(cabinet.getId(), advertId, triggerSource);
        if (eventId == null) {
            return new CampaignControlEnqueueResponse(
                    false, null, "Пауза этой кампании уже выполняется или ожидает в очереди");
        }
        return new CampaignControlEnqueueResponse(true, eventId, "Пауза кампании поставлена в очередь");
    }

    private void validateApiKey(Cabinet cabinet) {
        if (cabinet.getApiKey() == null || cabinet.getApiKey().isBlank()) {
            throw new IllegalArgumentException("У кабинета нет API-ключа");
        }
    }

    private WbPromotionCampaign findCampaignOrThrow(Long cabinetId, Long advertId) {
        return campaignRepository.findByAdvertIdAndCabinet_Id(advertId, cabinetId)
                .orElseThrow(() -> new IllegalArgumentException("Кампания не найдена в этом кабинете"));
    }

    private void validateStatusForStart(WbPromotionCampaign campaign) {
        WbCampaignStatus status = campaign.getStatus();
        if (status == null || !START_ALLOWED.contains(status)) {
            throw new IllegalArgumentException(
                    "Запуск доступен только для кампаний «Готово к запуску» или «На паузе»");
        }
    }

    private void validateStatusForPause(WbPromotionCampaign campaign) {
        WbCampaignStatus status = campaign.getStatus();
        if (status == null || !PAUSE_ALLOWED.contains(status)) {
            throw new IllegalArgumentException("Пауза доступна только для активных кампаний");
        }
    }

    private void checkRateLimit(Cabinet cabinet, WbApiEventType eventType) {
        CabinetTokenType tokenType = resolveTokenType(cabinet);
        long seconds = rateLimitService.secondsUntilAvailable(cabinet.getId(), eventType, tokenType);
        if (seconds > 0) {
            throw new CampaignControlRateLimitException(seconds);
        }
    }

    private boolean usesDirectScheduleControl(Cabinet cabinet) {
        return resolveTokenType(cabinet) == CabinetTokenType.PERSONAL;
    }

    /**
     * {@code tokenType} — transient; без overlay из integrations остаётся BASIC.
     */
    private CabinetTokenType resolveTokenType(Cabinet cabinet) {
        cabinetIntegrationMirrorService.overlayOntoCabinet(cabinet);
        return CabinetTokenType.effective(cabinet.getTokenType());
    }

    private void applyStartOnWb(Cabinet cabinet, Long advertId) {
        // До HTTP/sync: иначе sync ACTIVE попадёт в историю как «на стороннем ресурсе».
        scheduleControlNotifier.rememberExpectedStart(advertId, cabinet.getId());
        promotionApiClient.startCampaign(cabinet.getApiKey(), advertId);
        promotionCampaignSyncService.loadAndSaveAdvertsBatch(
                cabinet, cabinet.getApiKey(), List.of(advertId));
        promotionControlWriteService.clearBlock(cabinet.getId());
    }

    private void applyPauseOnWb(Cabinet cabinet, Long advertId) {
        promotionApiClient.pauseCampaign(cabinet.getApiKey(), advertId);
        promotionCampaignSyncService.loadAndSaveAdvertsBatch(
                cabinet, cabinet.getApiKey(), List.of(advertId));
        promotionControlWriteService.clearBlock(cabinet.getId());
    }

    private ScheduleControlAttemptResult handleUnauthorizedForSchedule(
            Cabinet cabinet,
            WbApiUnauthorizedScopeException exception
    ) {
        if (WbPromotionCampaignControlWriteService.isReadOnlyTokenError(exception)) {
            promotionControlWriteService.recordReadOnlyTokenBlock(cabinet.getId());
            return ScheduleControlAttemptResult.failed(WbPromotionCampaignControlWriteService.READ_ONLY_USER_MESSAGE);
        }
        return ScheduleControlAttemptResult.failed(exception.getMessage());
    }

    private ScheduleControlAttemptResult toScheduleResult(CampaignControlEnqueueResponse response) {
        if (response.enqueued()) {
            return ScheduleControlAttemptResult.enqueued(response.eventId());
        }
        return ScheduleControlAttemptResult.skippedPending();
    }

    /**
     * Исключение: лимит WB API, повтор позже.
     */
    public static class CampaignControlRateLimitException extends RuntimeException {
        private final long nextAvailableInSeconds;

        public CampaignControlRateLimitException(long nextAvailableInSeconds) {
            super("Превышен лимит запросов к WB API");
            this.nextAvailableInSeconds = nextAvailableInSeconds;
        }

        public long getNextAvailableInSeconds() {
            return nextAvailableInSeconds;
        }
    }
}
