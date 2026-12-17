package ru.oparin.solution.controller;

import jakarta.validation.Valid;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import ru.oparin.solution.dto.*;
import ru.oparin.solution.exception.UserException;
import ru.oparin.solution.model.*;
import ru.oparin.solution.repository.PlanRepository;
import ru.oparin.solution.repository.SubscriptionRepository;
import ru.oparin.solution.scheduler.AnalyticsScheduler;
import ru.oparin.solution.service.*;
import ru.oparin.solution.service.events.OzonApiEventService;
import ru.oparin.solution.service.events.WbApiEventService;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;
import java.util.stream.Collectors;

/**
 * Эндпоинты только для ADMIN.
 * В том числе ручной запуск обновления карточек и аналитики, управление планами и подписками.
 */
@RestController
@RequestMapping("/admin")
@Slf4j
public class AdminController {

    private final CabinetService cabinetService;
    private final AnalyticsScheduler analyticsScheduler;
    private final Executor taskExecutor;
    private final PlanRepository planRepository;
    private final SubscriptionRepository subscriptionRepository;
    private final AdminSubscriptionService adminSubscriptionService;
    private final AccountDeletionRequestService accountDeletionRequestService;
    private final UserService userService;
    private final WbApiEventService wbApiEventService;
    private final OzonApiEventService ozonApiEventService;
    private final MarketplaceSyncOrchestrator marketplaceSyncOrchestrator;

    public AdminController(CabinetService cabinetService,
                           AnalyticsScheduler analyticsScheduler,
                           @Qualifier("taskExecutor") Executor taskExecutor,
                           PlanRepository planRepository,
                           SubscriptionRepository subscriptionRepository,
                           AdminSubscriptionService adminSubscriptionService,
                           AccountDeletionRequestService accountDeletionRequestService,
                           UserService userService,
                           WbApiEventService wbApiEventService,
                           OzonApiEventService ozonApiEventService,
                           MarketplaceSyncOrchestrator marketplaceSyncOrchestrator) {
        this.cabinetService = cabinetService;
        this.analyticsScheduler = analyticsScheduler;
        this.taskExecutor = taskExecutor;
        this.planRepository = planRepository;
        this.subscriptionRepository = subscriptionRepository;
        this.adminSubscriptionService = adminSubscriptionService;
        this.accountDeletionRequestService = accountDeletionRequestService;
        this.userService = userService;
        this.wbApiEventService = wbApiEventService;
        this.ozonApiEventService = ozonApiEventService;
        this.marketplaceSyncOrchestrator = marketplaceSyncOrchestrator;
    }

    /**
     * Ручной запуск обновления карточек и загрузки аналитики для кабинета.
     * Создаётся цепочка событий WB API (как при ночном обновлении). Ограничение 6 часов не применяется.
     *
     * @param cabinetId ID кабинета (обязательно)
     * @param dateFrom  дата начала периода (необязательно, по умолчанию 14 дней назад)
     * @param dateTo    дата окончания периода (необязательно, по умолчанию вчера)
     */
    @PostMapping("/run-analytics")
    public ResponseEntity<Map<String, String>> runAnalytics(
            @RequestParam Long cabinetId,
            @RequestParam(required = false) LocalDate dateFrom,
            @RequestParam(required = false) LocalDate dateTo,
            @RequestParam(defaultValue = "true") boolean includeStocks
    ) {
        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(cabinetId);

        LocalDate to = dateTo != null ? dateTo : LocalDate.now().minusDays(1);
        LocalDate from = dateFrom != null ? dateFrom : to.minusDays(13);

        if (from.isAfter(to)) {
            throw new UserException("dateFrom не может быть позже dateTo", HttpStatus.BAD_REQUEST);
        }

        marketplaceSyncOrchestrator.enqueueCabinetUpdate(cabinet, from, to, includeStocks, "ADMIN_MANUAL_CABINET");

        String marketplaceLabel = cabinet.getMarketplaceType() != null ? cabinet.getMarketplaceType().name() : "WB";
        return ResponseEntity.accepted()
                .body(Map.of(
                        "message", "Обновление поставлено в очередь (" + marketplaceLabel + ")",
                        "cabinetId", String.valueOf(cabinetId),
                        "includeStocks", String.valueOf(includeStocks),
                        "dateFrom", from.toString(),
                        "dateTo", to.toString()
                ));
    }

    /**
     * Запуск полного обновления по всем кабинетам (как ночной шедулер): карточки, цены, остатки, кампании, аналитика, акции календаря.
     * Выполняется в фоне; эндпоинт сразу возвращает 202 Accepted.
     * Для админов и менеджеров действует ограничение: не чаще одного раза в 5 минут.
     */
    @PostMapping("/run-analytics-all")
    public ResponseEntity<?> runAnalyticsAll() {
        if (!analyticsScheduler.canRunAdminTriggeredUpdate()) {
            long remaining = analyticsScheduler.getAdminTriggerCooldownRemainingSeconds();
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of(
                            "message", "Обновление кабинетов можно запускать не чаще одного раза в 5 минут. Повторите попытку позже.",
                            "lastTriggeredAtMs", analyticsScheduler.getLastAdminTriggeredAtMs(),
                            "nextAvailableInSeconds", remaining
                    ));
        }
        analyticsScheduler.recordAdminTriggered();
        log.info("Ручной запуск полного обновления кабинетов через /admin/run-analytics-all");
        taskExecutor.execute(analyticsScheduler::runNightlyFullAnalyticsUpdate);
        return ResponseEntity.accepted()
                .body(Map.of("message", "Полное обновление по всем кабинетам запущено в фоне (как по расписанию)."));
    }

    /**
     * Статус кулдауна ручного запуска «обновить кабинеты» для админов и менеджеров (не чаще 1 раза в 5 минут).
     */
    @GetMapping("/trigger-cooldown")
    public ResponseEntity<Map<String, Object>> getTriggerCooldown() {
        long lastMs = analyticsScheduler.getLastAdminTriggeredAtMs();
        long remainingSeconds = analyticsScheduler.getAdminTriggerCooldownRemainingSeconds();
        return ResponseEntity.ok(Map.of(
                "lastTriggeredAtMs", lastMs,
                "canTrigger", remainingSeconds == 0,
                "nextAvailableInSeconds", remainingSeconds
        ));
    }

    @GetMapping("/wb-events")
    public ResponseEntity<PageResponse<WbApiEventDto>> getWbEvents(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) WbApiEventStatus status,
            @RequestParam(required = false) WbApiEventType eventType,
            @RequestParam(required = false) Long cabinetId,
            @RequestParam(defaultValue = WbApiEventSortField.DEFAULT_REQUEST_VALUE) WbApiEventSortField sortBy,
            @RequestParam(defaultValue = "DESC") org.springframework.data.domain.Sort.Direction sortDir
    ) {
        return ResponseEntity.ok(wbApiEventService.getEventsPage(page, size, status, eventType, cabinetId, sortBy, sortDir));
    }

    @GetMapping("/wb-events/{eventId}")
    public ResponseEntity<WbApiEventDto> getWbEvent(@PathVariable Long eventId) {
        return ResponseEntity.ok(wbApiEventService.getEventById(eventId));
    }

    @GetMapping("/wb-events/stats")
    public ResponseEntity<WbApiEventStatsDto> getWbEventsStats() {
        return ResponseEntity.ok(wbApiEventService.getStats());
    }

    @GetMapping("/wb-events/stats-by-type")
    public ResponseEntity<WbApiEventTypeStatsDto> getWbEventsStatsByType(
            @RequestParam(required = false) WbApiEventStatus status
    ) {
        return ResponseEntity.ok(wbApiEventService.getStatsByType(status));
    }

    @GetMapping("/wb-events/stats-by-cabinet")
    public ResponseEntity<WbApiEventCabinetStatsDto> getWbEventsStatsByCabinet(
            @RequestParam(required = false) WbApiEventStatus status,
            @RequestParam(required = false) WbApiEventType eventType
    ) {
        return ResponseEntity.ok(wbApiEventService.getStatsByCabinet(status, eventType));
    }

    @PostMapping("/wb-events/{eventId}/retry")
    public ResponseEntity<Map<String, String>> retryWbEvent(@PathVariable Long eventId) {
        wbApiEventService.retryNow(eventId);
        return ResponseEntity.ok(Map.of("message", "Событие отправлено на повторное выполнение"));
    }

    @PostMapping("/wb-events/retry-failed-final")
    public ResponseEntity<Map<String, String>> retryAllFailedFinalWbEvents() {
        int updated = wbApiEventService.retryAllFailedFinalNow();
        return ResponseEntity.ok(Map.of(
                "message", "События отправлены на повторное выполнение",
                "updatedCount", String.valueOf(updated)
        ));
    }

    @PostMapping("/wb-events/retry-cancelled")
    public ResponseEntity<Map<String, String>> retryAllCancelledWbEvents() {
        int updated = wbApiEventService.retryAllCancelledNow();
        return ResponseEntity.ok(Map.of(
                "message", "Отменённые события отправлены на повторное выполнение",
                "updatedCount", String.valueOf(updated)
        ));
    }

    @PostMapping("/wb-events/{eventId}/cancel")
    public ResponseEntity<Map<String, String>> cancelWbEvent(@PathVariable Long eventId) {
        wbApiEventService.cancel(eventId);
        return ResponseEntity.ok(Map.of("message", "Событие отменено"));
    }

    @GetMapping("/ozon-events")
    public ResponseEntity<PageResponse<OzonApiEventDto>> getOzonEvents(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) OzonApiEventStatus status,
            @RequestParam(required = false) OzonApiEventType eventType,
            @RequestParam(required = false) Long cabinetId,
            @RequestParam(defaultValue = OzonApiEventSortField.DEFAULT_REQUEST_VALUE) OzonApiEventSortField sortBy,
            @RequestParam(defaultValue = "DESC") org.springframework.data.domain.Sort.Direction sortDir
    ) {
        return ResponseEntity.ok(ozonApiEventService.getEventsPage(page, size, status, eventType, cabinetId, sortBy, sortDir));
    }

    @GetMapping("/ozon-events/{eventId}")
    public ResponseEntity<OzonApiEventDto> getOzonEvent(@PathVariable Long eventId) {
        return ResponseEntity.ok(ozonApiEventService.getEventById(eventId));
    }

    @GetMapping("/ozon-events/stats")
    public ResponseEntity<OzonApiEventStatsDto> getOzonEventsStats() {
        return ResponseEntity.ok(ozonApiEventService.getStats());
    }

    @GetMapping("/ozon-events/stats-by-type")
    public ResponseEntity<OzonApiEventTypeStatsDto> getOzonEventsStatsByType(
            @RequestParam(required = false) OzonApiEventStatus status
    ) {
        return ResponseEntity.ok(ozonApiEventService.getStatsByType(status));
    }

    @GetMapping("/ozon-events/stats-by-cabinet")
    public ResponseEntity<OzonApiEventCabinetStatsDto> getOzonEventsStatsByCabinet(
            @RequestParam(required = false) OzonApiEventStatus status,
            @RequestParam(required = false) OzonApiEventType eventType
    ) {
        return ResponseEntity.ok(ozonApiEventService.getStatsByCabinet(status, eventType));
    }

    @PostMapping("/ozon-events/{eventId}/retry")
    public ResponseEntity<Map<String, String>> retryOzonEvent(@PathVariable Long eventId) {
        ozonApiEventService.retryNow(eventId);
        return ResponseEntity.ok(Map.of("message", "Событие отправлено на повторное выполнение"));
    }

    @PostMapping("/ozon-events/retry-failed-final")
    public ResponseEntity<Map<String, String>> retryAllFailedFinalOzonEvents() {
        int updated = ozonApiEventService.retryAllFailedFinalNow();
        return ResponseEntity.ok(Map.of(
                "message", "События отправлены на повторное выполнение",
                "updatedCount", String.valueOf(updated)
        ));
    }

    @PostMapping("/ozon-events/retry-cancelled")
    public ResponseEntity<Map<String, String>> retryAllCancelledOzonEvents() {
        int updated = ozonApiEventService.retryAllCancelledNow();
        return ResponseEntity.ok(Map.of(
                "message", "Отменённые события отправлены на повторное выполнение",
                "updatedCount", String.valueOf(updated)
        ));
    }

    @PostMapping("/ozon-events/{eventId}/cancel")
    public ResponseEntity<Map<String, String>> cancelOzonEvent(@PathVariable Long eventId) {
        ozonApiEventService.cancel(eventId);
        return ResponseEntity.ok(Map.of("message", "Событие отменено"));
    }

    // ————— Управление планами —————

    @GetMapping("/plans")
    public ResponseEntity<List<PlanDto>> getAllPlans() {
        List<PlanDto> list = planRepository.findAllByOrderBySortOrderAsc().stream()
                .map(this::toPlanDto)
                .collect(Collectors.toList());
        return ResponseEntity.ok(list);
    }

    @PostMapping("/plans")
    public ResponseEntity<PlanDto> createPlan(@Valid @RequestBody CreatePlanRequest request) {
        Plan plan = Plan.builder()
                .name(request.getName())
                .description(request.getDescription())
                .priceRub(request.getPriceRub())
                .periodDays(request.getPeriodDays())
                .minCabinets(request.getMinCabinets())
                .maxCabinets(request.getMaxCabinets())
                .sortOrder(request.getSortOrder() != null ? request.getSortOrder() : 0)
                .isActive(request.getIsActive() != null ? request.getIsActive() : true)
                .code(request.getCode())
                .periodType(request.getPeriodType())
                .kind(request.getKind())
                .creditAmount(request.getCreditAmount())
                .build();
        plan = planRepository.save(plan);
        return ResponseEntity.status(HttpStatus.CREATED).body(toPlanDto(plan));
    }

    @PutMapping("/plans/{id}")
    public ResponseEntity<PlanDto> updatePlan(@PathVariable Long id, @Valid @RequestBody UpdatePlanRequest request) {
        Plan plan = planRepository.findById(id)
                .orElseThrow(() -> new UserException("План не найден", HttpStatus.NOT_FOUND));
        if (request.getName() != null) plan.setName(request.getName());
        if (request.getDescription() != null) plan.setDescription(request.getDescription());
        if (request.getPriceRub() != null) plan.setPriceRub(request.getPriceRub());
        if (request.getPeriodDays() != null) plan.setPeriodDays(request.getPeriodDays());
        if (request.getMinCabinets() != null) plan.setMinCabinets(request.getMinCabinets());
        if (request.getMaxCabinets() != null) plan.setMaxCabinets(request.getMaxCabinets());
        if (request.getSortOrder() != null) plan.setSortOrder(request.getSortOrder());
        if (request.getIsActive() != null) plan.setIsActive(request.getIsActive());
        if (request.getCode() != null) plan.setCode(request.getCode());
        if (request.getPeriodType() != null) plan.setPeriodType(request.getPeriodType());
        if (request.getKind() != null) plan.setKind(request.getKind());
        if (request.getCreditAmount() != null) plan.setCreditAmount(request.getCreditAmount());
        plan = planRepository.save(plan);
        return ResponseEntity.ok(toPlanDto(plan));
    }

    private PlanDto toPlanDto(Plan p) {
        return PlanMapper.toDto(p);
    }

    // ————— Подписки и платежи по пользователю —————

    @GetMapping("/users/{userId}/subscriptions")
    public ResponseEntity<List<SubscriptionDto>> getUserSubscriptions(@PathVariable Long userId) {
        return ResponseEntity.ok(adminSubscriptionService.getSubscriptionsByUserId(userId));
    }

    @GetMapping("/users/{userId}/payments")
    public ResponseEntity<List<PaymentDto>> getUserPayments(@PathVariable Long userId) {
        return ResponseEntity.ok(adminSubscriptionService.getPaymentsByUserId(userId));
    }

    /**
     * Постраничный список всех платежей (вкладка «Платежи» в тарифах).
     */
    @GetMapping("/payments")
    public ResponseEntity<PageResponse<AdminPaymentDto>> getPayments(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String email,
            @RequestParam(required = false) String status
    ) {
        User admin = userService.findByEmail(
                SecurityContextHolder.getContext().getAuthentication().getName());
        return ResponseEntity.ok(adminSubscriptionService.pagePayments(admin, page, size, email, status));
    }

    /** Ручное назначение/продление подписки кабинету. */
    @PostMapping("/subscription/extend")
    public ResponseEntity<SubscriptionDto> extendSubscription(@Valid @RequestBody ExtendSubscriptionRequest request) {
        SubscriptionDto dto = adminSubscriptionService.extendSubscription(
                request.getUserId(),
                request.getCabinetId(),
                request.getPlanId(),
                request.getExpiresAt(),
                request.getAbCredits()
        );
        return ResponseEntity.ok(dto);
    }

    /**
     * Постраничный обзор тарифов и услуг кабинетов.
     * Важно: объявлен до {@code /cabinets/{cabinetId}/...}, чтобы path не перехватывался.
     */
    @GetMapping("/cabinets/billing")
    public ResponseEntity<PageResponse<CabinetBillingOverviewDto>> getCabinetsBilling(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = CabinetBillingSortField.DEFAULT_REQUEST_VALUE) CabinetBillingSortField sortBy,
            @RequestParam(defaultValue = "DESC") org.springframework.data.domain.Sort.Direction sortDir
    ) {
        User admin = userService.findByEmail(
                SecurityContextHolder.getContext().getAuthentication().getName());
        return ResponseEntity.ok(adminSubscriptionService.pageCabinetBilling(
                admin, page, size, search, sortBy, sortDir));
    }

    @GetMapping("/cabinets/{cabinetId}/subscriptions")
    public ResponseEntity<List<SubscriptionDto>> getCabinetSubscriptions(@PathVariable Long cabinetId) {
        return ResponseEntity.ok(adminSubscriptionService.getSubscriptionsByCabinetId(cabinetId));
    }

    @GetMapping("/deletion-requests")
    public ResponseEntity<List<AccountDeletionRequestAdminDto>> listDeletionRequests() {
        return ResponseEntity.ok(accountDeletionRequestService.listAll());
    }

    /**
     * Число ожидающих заявок на удаление (для бейджа в профиле админа).
     */
    @GetMapping("/deletion-requests/pending-count")
    public ResponseEntity<Map<String, Long>> pendingDeletionRequestsCount() {
        return ResponseEntity.ok(Map.of("count", accountDeletionRequestService.countPending()));
    }

    @PostMapping("/deletion-requests/{requestId}/approve")
    public ResponseEntity<Map<String, String>> approveDeletionRequest(@PathVariable Long requestId) {
        User admin = userService.findByEmail(SecurityContextHolder.getContext().getAuthentication().getName());
        accountDeletionRequestService.approve(admin, requestId);
        return ResponseEntity.ok(Map.of("message", "Заявка одобрена, удаление запущено"));
    }

    /**
     * Отклонение заявки на удаление аккаунта.
     */
    @PostMapping("/deletion-requests/{requestId}/reject")
    public ResponseEntity<Map<String, String>> rejectDeletionRequest(@PathVariable Long requestId) {
        User admin = userService.findByEmail(SecurityContextHolder.getContext().getAuthentication().getName());
        accountDeletionRequestService.reject(admin, requestId);
        return ResponseEntity.ok(Map.of("message", "Заявка отклонена"));
    }
}
