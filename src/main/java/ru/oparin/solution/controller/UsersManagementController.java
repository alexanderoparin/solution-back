package ru.oparin.solution.controller;

import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.*;
import ru.oparin.solution.dto.*;
import ru.oparin.solution.dto.cabinet.CabinetDto;
import ru.oparin.solution.dto.cabinet.ManagedCabinetRowDto;
import ru.oparin.solution.dto.cabinet.UpdateCabinetRequest;
import ru.oparin.solution.dto.cabinet.WorkContextCabinetDto;
import ru.oparin.solution.model.*;
import ru.oparin.solution.scheduler.AnalyticsScheduler;
import ru.oparin.solution.service.*;
import ru.oparin.solution.service.events.OzonApiEventService;
import ru.oparin.solution.service.events.WbApiEventService;
import ru.oparin.solution.service.events.payload.WbMainStepPayload;

import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Контроллер для управления пользователями.
 * MANAGER видит селлеров с активным grant; ADMIN управляет MANAGER'ами, SELLER управляет WORKER'ами и выдаёт доступ менеджерам.
 */
@RestController
@RequestMapping("/users")
@RequiredArgsConstructor
@Slf4j
public class UsersManagementController {

    private static final String MESSAGE_FORBIDDEN = "Недостаточно прав";
    private static final String MESSAGE_ADMIN_ONLY = "Доступно только для администратора";

    private final UserService userService;
    private final CabinetService cabinetService;
    private final WbApiKeyService wbApiKeyService;
    private final OzonApiKeyService ozonApiKeyService;
    private final OzonPerformanceCredentialsService ozonPerformanceCredentialsService;
    private final AnalyticsScheduler analyticsScheduler;
    private final WbProductCardAnalyticsService productCardAnalyticsService;
    private final WbApiEventService wbApiEventService;
    private final OzonApiEventService ozonApiEventService;

    /**
     * Постраничное получение списка пользователей, которыми может управлять текущий пользователь.
     *
     * @param page номер страницы (0-based)
     * @param size размер страницы
     * @param authentication данные аутентификации
     * @return страница пользователей
     */
    @GetMapping
    public ResponseEntity<PageResponse<UserListItemDto>> getManagedUsers(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String email,
            @RequestParam(required = false) Boolean onlySellers,
            @RequestParam(defaultValue = UserSortField.DEFAULT_REQUEST_VALUE) UserSortField sortBy,
            @RequestParam(defaultValue = "DESC") Sort.Direction sortDir,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        boolean onlySellersValue = onlySellers != null && onlySellers;
        Pageable pageable = PageRequest.of(page, Math.clamp(size, 1, 100));
        var userPage = userService.getManagedUsersPageDto(currentUser, pageable, email, onlySellersValue, sortBy, sortDir);
        PageResponse<UserListItemDto> response = PageResponse.<UserListItemDto>builder()
                .content(userPage.getContent())
                .totalElements(userPage.getTotalElements())
                .totalPages(userPage.getTotalPages())
                .size(userPage.getSize())
                .number(userPage.getNumber())
                .build();
        return ResponseEntity.ok(response);
    }

    /**
     * Получение списка активных селлеров для аналитики.
     * Для ADMIN возвращает всех активных селлеров.
     * Для MANAGER возвращает только своих активных селлеров.
     *
     * @param authentication данные аутентификации
     * @return список активных селлеров
     */
    @GetMapping("/active-sellers")
    public ResponseEntity<List<UserListItemDto>> getActiveSellers(Authentication authentication) {
        User currentUser = getCurrentUser(authentication);
        List<UserListItemDto> sellers = userService.getActiveSellers(currentUser);
        return ResponseEntity.ok(sellers);
    }

    /**
     * Запуск полного обновления по всем активным кабинетам (как ночной шедулер).
     * Доступно для ADMIN и MANAGER. Кулдаун: не чаще одного раза в 5 минут.
     */
    @PostMapping("/trigger-all-cabinets-update")
    public ResponseEntity<?> triggerAllCabinetsUpdate(
            @RequestParam(defaultValue = "false") boolean includeStocks,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return forbiddenMessageResponse(MESSAGE_FORBIDDEN);
        }

        if (!analyticsScheduler.canRunAdminTriggeredUpdate()) {
            long remaining = analyticsScheduler.getAdminTriggerCooldownRemainingSeconds();
            return ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .body(Map.of(
                            "message", "Обновление всех кабинетов можно запускать не чаще одного раза в 5 минут. Повторите попытку позже.",
                            "lastTriggeredAtMs", analyticsScheduler.getLastAdminTriggeredAtMs(),
                            "nextAvailableInSeconds", remaining
                    ));
        }

        analyticsScheduler.recordAdminTriggered();
        log.info("Ручной запуск полного обновления кабинетов: role={}, userId={}, email={}, includeStocks={}",
                currentUser.getRole(), currentUser.getId(), currentUser.getEmail(), includeStocks);
        analyticsScheduler.runFullAnalyticsUpdateAsync(includeStocks);
        String message = includeStocks
                ? "Полное обновление всех активных кабинетов (включая остатки) запущено в фоне."
                : "Полное обновление всех активных кабинетов запущено в фоне.";
        return acceptedMessageResponse(message);
    }

    /**
     * Создание нового пользователя.
     *
     * @param request данные для создания пользователя
     * @param authentication данные аутентификации
     * @return созданный пользователь
     */
    @PostMapping
    public ResponseEntity<UserListItemDto> createUser(
            @Valid @RequestBody CreateUserRequest request,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        User createdUser = userService.createUser(request, currentUser);
        UserListItemDto dto = userService.toUserListItemDto(createdUser);
        return ResponseEntity.status(HttpStatus.CREATED).body(dto);
    }

    /**
     * Обновление пользователя.
     *
     * @param userId ID пользователя
     * @param request данные для обновления
     * @param authentication данные аутентификации
     * @return обновленный пользователь
     */
    @PutMapping("/{userId}")
    public ResponseEntity<UserListItemDto> updateUser(
            @PathVariable Long userId,
            @Valid @RequestBody UpdateUserRequest request,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        User updatedUser = userService.updateUser(userId, request, currentUser);
        UserListItemDto dto = userService.toUserListItemDto(updatedUser);
        return ResponseEntity.ok(dto);
    }

    /**
     * Переключение активности пользователя.
     *
     * @param userId ID пользователя
     * @param authentication данные аутентификации
     * @return сообщение об успешном обновлении
     */
    @PutMapping("/{userId}/toggle-active")
    public ResponseEntity<MessageResponse> toggleUserActive(
            @PathVariable Long userId,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        userService.toggleUserActive(userId, currentUser);
        return ResponseEntity.ok(MessageResponse.builder()
                .message("Статус активности пользователя изменен")
                .build());
    }

    /**
     * Полное удаление пользователя и всех связанных записей из БД.
     * Доступно только для ADMIN. Нельзя удалить себя или другого админа.
     *
     * @param userId ID пользователя для удаления
     * @param authentication данные аутентификации
     * @return сообщение об успешном удалении
     */
    @DeleteMapping("/{userId}")
    public ResponseEntity<MessageResponse> deleteUser(
            @PathVariable Long userId,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        log.info("[Удаление пользователя] Запрос: удалить userId={}, инициатор: {} ({}), роль: {}", userId, currentUser.getEmail(), currentUser.getId(), currentUser.getRole());
        userService.deleteUser(userId, currentUser);
        return ResponseEntity.ok(MessageResponse.builder()
                .message("Удаление запущено. Выполняется в фоновом режиме.")
                .build());
    }

    /**
     * Постраничный плоский список кабинетов в зоне видимости ADMIN/MANAGER (режим «Кабинеты»).
     */
    @GetMapping("/managed-cabinets")
    public ResponseEntity<PageResponse<ManagedCabinetRowDto>> getManagedCabinets(
            @RequestParam(defaultValue = "0") int page,
            @RequestParam(defaultValue = "20") int size,
            @RequestParam(required = false) String search,
            @RequestParam(defaultValue = "true") boolean onlyActive,
            @RequestParam(required = false) MarketplaceType marketplaceType,
            @RequestParam(defaultValue = ManagedCabinetSortField.DEFAULT_REQUEST_VALUE) ManagedCabinetSortField sortBy,
            @RequestParam(defaultValue = "DESC") Sort.Direction sortDir,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        Pageable pageable = PageRequest.of(page, Math.clamp(size, 1, 100), CabinetService.sortForManagedList(sortBy, sortDir));
        var cabinetPage = cabinetService.pageManagedCabinets(currentUser, pageable, search, onlyActive, marketplaceType);
        PageResponse<ManagedCabinetRowDto> response = PageResponse.<ManagedCabinetRowDto>builder()
                .content(cabinetPage.getContent())
                .totalElements(cabinetPage.getTotalElements())
                .totalPages(cabinetPage.getTotalPages())
                .size(cabinetPage.getSize())
                .number(cabinetPage.getNumber())
                .build();
        return ResponseEntity.ok(response);
    }

    /**
     * Кабинеты с API-ключом для переключения контекста в шапке (алфавит по названию кабинета).
     */
    @GetMapping("/work-context-cabinets")
    public ResponseEntity<List<WorkContextCabinetDto>> getWorkContextCabinets(Authentication authentication) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        return ResponseEntity.ok(cabinetService.listWorkContextCabinets(currentUser));
    }

    /**
     * Список кабинетов селлера. Доступно только для ADMIN и MANAGER (для своего селлера).
     */
    @GetMapping("/{sellerId}/cabinets")
    public ResponseEntity<List<CabinetDto>> getSellerCabinets(
            @PathVariable Long sellerId,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        User seller = userService.findById(sellerId);
        if (seller.getRole() != Role.USER) {
            return ResponseEntity.badRequest().build();
        }
        List<CabinetDto> cabinets = cabinetService.listByUserId(seller.getId());
        return ResponseEntity.ok(cabinets);
    }

    /**
     * Принудительный запуск обновления данных для указанного селлера.
     * Доступно только для ADMIN и MANAGER.
     *
     * @param sellerId ID селлера
     * @param authentication данные аутентификации
     * @return сообщение об успешном запуске обновления
     */
    @PostMapping("/{sellerId}/trigger-update")
    public ResponseEntity<MessageResponse> triggerSellerDataUpdate(
            @PathVariable Long sellerId,
            @RequestParam(defaultValue = "false") boolean includeStocks,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);

        if (!isAdmin(currentUser)) {
            return forbiddenMessageResponse("Недостаточно прав для выполнения операции");
        }

        User seller = userService.findById(sellerId);
        if (seller.getRole() != Role.USER) {
            return ResponseEntity.badRequest()
                    .body(MessageResponse.builder()
                            .message("Указанный пользователь не является владельцем кабинетов")
                            .build());
        }

        log.info("Ручной запуск обновления данных по пользователю: initiatedByRole={}, initiatedById={}, initiatedByEmail={}, sellerId={}, sellerEmail={}, includeStocks={}",
                currentUser.getRole(), currentUser.getId(), currentUser.getEmail(), seller.getId(), seller.getEmail(), includeStocks);

        analyticsScheduler.triggerManualUpdate(seller, true, includeStocks);

        return okMessageResponse(includeStocks
                ? "Обновление данных (включая остатки) запущено. Процесс выполняется в фоновом режиме. Данные будут доступны через несколько минут."
                : "Обновление данных запущено. Процесс выполняется в фоновом режиме. Данные будут доступны через несколько минут.");
    }

    /**
     * Удаление только кабинета (без удаления пользователя). Только ADMIN.
     * Кабинет сразу скрывается из списков, очистка данных — в фоне.
     */
    @DeleteMapping("/cabinets/{cabinetId}")
    public ResponseEntity<MessageResponse> deleteCabinet(
            @PathVariable Long cabinetId,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return forbiddenMessageResponse(MESSAGE_ADMIN_ONLY);
        }
        log.info(
                "[Удаление кабинета] ADMIN-запрос: cabinetId={}, инициатор: {} ({})",
                cabinetId,
                currentUser.getEmail(),
                currentUser.getId()
        );
        cabinetService.requestDeletionByAdmin(cabinetId, currentUser);
        return ResponseEntity.accepted()
                .body(MessageResponse.builder()
                        .message("Удаление кабинета запущено. Кабинет исчезнет из списка, очистка данных займёт несколько минут.")
                        .build());
    }

    /**
     * Принудительный запуск обновления данных для указанного кабинета.
     * Ограничение 6 ч и даты считаются по этому кабинету.
     * Доступно для ADMIN и MANAGER (кабинет должен принадлежать селлеру, к которому есть доступ).
     */
    @PostMapping("/cabinets/{cabinetId}/trigger-update")
    public ResponseEntity<MessageResponse> triggerCabinetDataUpdate(
            @PathVariable Long cabinetId,
            @RequestParam(defaultValue = "true") boolean includeStocks,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return forbiddenMessageResponse(MESSAGE_FORBIDDEN);
        }
        cabinetService.validateCabinetAccessForUpdate(cabinetId, currentUser);
        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(cabinetId);
        log.info("Ручной запуск обновления данных по кабинету: initiatedByRole={}, initiatedById={}, initiatedByEmail={}, cabinetId={}, sellerEmail={}, includeStocks={}",
                currentUser.getRole(), currentUser.getId(), currentUser.getEmail(), cabinetId,
                cabinet.getUser() != null ? cabinet.getUser().getEmail() : null, includeStocks);
        boolean skipIntervalCheck = true;
        analyticsScheduler.triggerManualUpdateByCabinet(cabinetId, skipIntervalCheck, includeStocks);
        return okMessageResponse(includeStocks
                ? "Обновление данных (каталог, цены, остатки) запущено. Процесс выполняется в фоновом режиме."
                : "Обновление данных запущено. Процесс выполняется в фоновом режиме. Данные будут доступны через несколько минут.");
    }

    /**
     * Запуск валидации API ключа кабинета (для админа/менеджера при просмотре кабинетов селлера).
     * Те же права доступа, что и для trigger-update.
     */
    @PostMapping("/cabinets/{cabinetId}/validate-api-key")
    public ResponseEntity<MessageResponse> validateCabinetApiKey(
            @PathVariable Long cabinetId,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return forbiddenMessageResponse(MESSAGE_FORBIDDEN);
        }
        cabinetService.validateCabinetAccessForUpdate(cabinetId, currentUser);
        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(cabinetId);
        if (cabinet.getMarketplaceType() == MarketplaceType.OZON) {
            ozonApiKeyService.validateApiKeyByCabinet(cabinet);
        } else {
            wbApiKeyService.validateApiKeyByCabinet(cabinet);
        }
        boolean valid = Boolean.TRUE.equals(cabinet.getIsValid());
        String message = valid
                ? (cabinet.getMarketplaceType() == MarketplaceType.OZON
                        ? "Api-Key Ozon валиден"
                        : "API ключ валиден")
                : (cabinet.getValidationError() != null
                        ? cabinet.getValidationError()
                        : "API ключ не прошёл проверку");
        return valid ? okMessageResponse(message)
                : ResponseEntity.status(HttpStatus.BAD_REQUEST).body(MessageResponse.builder().message(message).build());
    }

    /**
     * Обновление API ключа (и/или имени) кабинета селлера (для админа/менеджера). Те же права доступа, что и для validate-api-key.
     */
    @PatchMapping("/cabinets/{cabinetId}")
    public ResponseEntity<CabinetDto> updateSellerCabinet(
            @PathVariable Long cabinetId,
            @Valid @RequestBody UpdateCabinetRequest request,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).build();
        }
        cabinetService.validateCabinetAccessForUpdate(cabinetId, currentUser);
        boolean hasCredentialsUpdate = request.getApiKey() != null
                || request.getTokenType() != null
                || request.getOzonClientId() != null
                || request.getOzonPerformanceClientId() != null
                || request.getOzonPerformanceClientSecret() != null
                || request.getOzonSubscriptionTypeOverride() != null;
        if (hasCredentialsUpdate) {
            CabinetDto updated = cabinetService.updateCredentials(cabinetId, request);
            return ResponseEntity.ok(updated);
        }
        if (request.getName() != null && !request.getName().isBlank()) {
            Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(cabinetId);
            cabinet.setName(request.getName().trim());
            cabinetService.save(cabinet);
            CabinetDto updated = cabinetService.getByIdAndUserId(cabinetId, cabinet.getUser().getId());
            return ResponseEntity.ok(updated);
        }
        return ResponseEntity.badRequest().build();
    }

    /**
     * Запуск только обновления остатков по кабинету.
     * Доступно владельцу кабинета (SELLER), ADMIN и MANAGER (с доступом к кабинету).
     * Ограничение: не чаще одного раза в час.
     */
    @PostMapping("/cabinets/{cabinetId}/trigger-stocks-update")
    public ResponseEntity<MessageResponse> triggerCabinetStocksUpdate(
            @PathVariable Long cabinetId,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        cabinetService.validateCabinetAccessForStocksUpdate(cabinetId, currentUser);
        productCardAnalyticsService.validateStocksUpdateInterval(cabinetId);
        productCardAnalyticsService.recordStocksUpdateTriggered(cabinetId);
        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(cabinetId);
        if (cabinet.getMarketplaceType() == MarketplaceType.OZON) {
            ozonApiEventService.enqueueStocksCabinetEvent(cabinetId, "MANUAL_STOCKS_ONLY");
            return okMessageResponse("Обновление остатков Ozon поставлено в очередь событий.");
        }
        wbApiEventService.enqueueAllStocksByNmIdForCabinet(cabinetId, "MANUAL_STOCKS_ONLY");
        return okMessageResponse("Обновление остатков поставлено в очередь событий WB API.");
    }

    /**
     * Запуск только синхронизации аналитики продаж Ozon ({@code /v1/analytics/data}).
     * Для WB не используется — там аналитика идёт в составе полного обновления.
     */
    @PostMapping("/cabinets/{cabinetId}/trigger-ozon-analytics-update")
    public ResponseEntity<MessageResponse> triggerOzonAnalyticsUpdate(
            @PathVariable Long cabinetId,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(cabinetId);
        cabinetService.validateCabinetAccessForStocksUpdate(cabinetId, currentUser);
        if (cabinet.getMarketplaceType() != MarketplaceType.OZON) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse("Эндпоинт доступен только для Ozon-кабинетов"));
        }
        ozonApiEventService.enqueueAnalyticsDataCabinetEvent(cabinetId, "MANUAL_ANALYTICS_ONLY");
        return okMessageResponse("Синхронизация аналитики Ozon поставлена в очередь событий.");
    }

    /**
     * Запуск синхронизации списка рекламных кампаний Ozon (Performance API).
     */
    @PostMapping("/cabinets/{cabinetId}/trigger-ozon-campaigns-sync")
    public ResponseEntity<MessageResponse> triggerOzonCampaignsSync(
            @PathVariable Long cabinetId,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        cabinetService.validateCabinetAccessForStocksUpdate(cabinetId, currentUser);
        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(cabinetId);
        if (cabinet.getMarketplaceType() != MarketplaceType.OZON) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse("Эндпоинт доступен только для Ozon-кабинетов"));
        }
        if (!ozonPerformanceCredentialsService.hasUsableCredentials(cabinet)) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse("Сначала задайте и проверьте Performance credentials Ozon"));
        }
        LocalDate dateTo = LocalDate.now().minusDays(1);
        LocalDate dateFrom = dateTo.minusDays(13);
        ozonApiEventService.enqueueCampaignStatsCabinetEvent(
                cabinetId, dateFrom, dateTo, "MANUAL_CAMPAIGNS_ONLY");
        return okMessageResponse("Синхронизация РК и статистики Ozon поставлена в очередь событий.");
    }

    /**
     * Валидация Performance credentials Ozon (client_id + client_secret).
     */
    @PostMapping("/cabinets/{cabinetId}/validate-ozon-performance")
    public ResponseEntity<MessageResponse> validateOzonPerformanceCredentials(
            @PathVariable Long cabinetId,
            Authentication authentication
    ) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return forbiddenMessageResponse(MESSAGE_FORBIDDEN);
        }
        cabinetService.validateCabinetAccessForUpdate(cabinetId, currentUser);
        Cabinet cabinet = cabinetService.findByIdWithUserOrThrow(cabinetId);
        if (cabinet.getMarketplaceType() != MarketplaceType.OZON) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(new MessageResponse("Кабинет не является Ozon"));
        }
        ozonPerformanceCredentialsService.validateByCabinet(cabinet);
        boolean valid = Boolean.TRUE.equals(cabinet.getOzonPerformanceIsValid());
        String message = valid
                ? "Performance credentials Ozon валидны"
                : (cabinet.getOzonPerformanceValidationError() != null
                        ? cabinet.getOzonPerformanceValidationError()
                        : "Performance credentials не прошли проверку");
        return valid ? okMessageResponse(message)
                : ResponseEntity.status(HttpStatus.BAD_REQUEST).body(MessageResponse.builder().message(message).build());
    }

    /**
     * Принудительный запуск обновления данных по акциям календаря WB для всех кабинетов.
     * GET, тело не требуется. Доступно только для ADMIN.
     *
     * @param authentication данные аутентификации
     * @return сообщение о запуске
     */
    @GetMapping("/trigger-promotions-update")
    public ResponseEntity<MessageResponse> triggerPromotionsUpdate(Authentication authentication) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return forbiddenMessageResponse(MESSAGE_ADMIN_ONLY);
        }
        LocalDate d = LocalDate.now();
        WbMainStepPayload payload = WbMainStepPayload.builder()
                .dateFrom(d)
                .dateTo(d)
                .includeStocks(false)
                .build();
        List<Cabinet> cabinets = cabinetService.findCabinetsWithApiKeyAndUser(Role.USER);
        for (Cabinet c : cabinets) {
            wbApiEventService.enqueuePromotionCalendarSyncCabinetEvent(c.getId(), payload, "ADMIN_BULK_CALENDAR");
        }
        return okMessageResponse("Обновление календаря акций поставлено в очередь для " + cabinets.size() + " кабинетов.");
    }

    /**
     * Принудительный запуск синхронизации рейтинга по товарам (item-rating) для всех кабинетов.
     * GET, тело не требуется. Доступно только для ADMIN.
     *
     * @param authentication данные аутентификации
     * @return сообщение о запуске
     */
    @GetMapping("/trigger-item-rating-update")
    public ResponseEntity<MessageResponse> triggerItemRatingUpdate(Authentication authentication) {
        User currentUser = getCurrentUser(authentication);
        if (!isAdmin(currentUser)) {
            return forbiddenMessageResponse(MESSAGE_ADMIN_ONLY);
        }
        LocalDate d = LocalDate.now();
        WbMainStepPayload payload = WbMainStepPayload.builder()
                .dateFrom(d)
                .dateTo(d)
                .includeStocks(false)
                .build();
        List<Cabinet> cabinets = cabinetService.findCabinetsWithApiKeyAndUser(Role.USER).stream()
                .filter(c -> CabinetTokenType.effective(c.getTokenType()).supportsItemRating())
                .toList();
        for (Cabinet c : cabinets) {
            wbApiEventService.enqueueItemRatingSyncCabinetEvent(c.getId(), payload, "ADMIN_BULK_ITEM_RATING");
        }
        return okMessageResponse("Синхронизация рейтинга item-rating поставлена в очередь для " + cabinets.size() + " кабинетов.");
    }

    /**
     * Получает текущего пользователя из аутентификации.
     */
    private User getCurrentUser(Authentication authentication) {
        return userService.findByEmail(authentication.getName());
    }

    private boolean isAdmin(User currentUser) {
        return currentUser.getRole() == Role.ADMIN;
    }

    private ResponseEntity<MessageResponse> forbiddenMessageResponse(String message) {
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .body(MessageResponse.builder().message(message).build());
    }

    private ResponseEntity<MessageResponse> okMessageResponse(String message) {
        return ResponseEntity.ok(MessageResponse.builder().message(message).build());
    }

    private ResponseEntity<MessageResponse> acceptedMessageResponse(String message) {
        return ResponseEntity.accepted().body(MessageResponse.builder().message(message).build());
    }
}

