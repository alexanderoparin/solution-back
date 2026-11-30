package ru.oparin.solution.service.events;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.spring.annotation.SchedulerLock;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Component;
import ru.oparin.solution.config.WbEventsProperties;
import ru.oparin.solution.exception.WbRateLimitDeferException;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.WbApiEvent;
import ru.oparin.solution.model.WbApiEventType;
import ru.oparin.solution.repository.WbProductCardRepository;
import ru.oparin.solution.service.CabinetIntegrationMirrorService;
import ru.oparin.solution.service.events.payload.WbAnalyticsSalesFunnelPayload;
import ru.oparin.solution.service.events.payload.WbStocksByNmIdPayload;
import ru.oparin.solution.service.wb.WbApiEventAttemptContext;
import ru.oparin.solution.util.WbTokenAuthErrors;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

@Component
@RequiredArgsConstructor
@Slf4j
public class WbApiEventDispatcher {

    private final WbApiEventService eventService;
    private final WbEventRateLimitService rateLimitService;
    private final ApplicationContext applicationContext;
    private final WbEventsProperties wbEventsProperties;
    private final WbProductCardRepository productCardRepository;
    private final CabinetIntegrationMirrorService cabinetIntegrationMirrorService;
    @Qualifier("cabinetUpdateExecutor")
    private final ThreadPoolTaskExecutor cabinetUpdateExecutor;

    /**
     * Не Spring-bean: иначе {@code @Scheduled} начнёт выполняться в этом однопоточном планировщике.
     */
    private ScheduledExecutorService executionTimeoutScheduler;

    /** Поток, выполняющий {@link #executeRunningEvent}; нужен для interrupt по таймауту. */
    private final ConcurrentMap<Long, Thread> runningThreadsByEventId = new ConcurrentHashMap<>();
    /** Событие уже переведено в retry по таймауту выполнения. */
    private final ConcurrentMap<Long, AtomicBoolean> executionTimedOutByEventId = new ConcurrentHashMap<>();

    @PostConstruct
    void initExecutionTimeoutScheduler() {
        executionTimeoutScheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "wb-event-exec-timeout");
            thread.setDaemon(true);
            return thread;
        });
    }

    @PreDestroy
    void shutdownExecutionTimeoutScheduler() {
        if (executionTimeoutScheduler != null) {
            executionTimeoutScheduler.shutdownNow();
        }
    }

    @Scheduled(fixedDelayString = "${app.wb-events.poll-delay-ms}")
    @SchedulerLock(name = "wbApiEventDispatcherPoll", lockAtLeastFor = "PT1S", lockAtMostFor = "PT1M")
    public void pollAndExecute() {
        List<WbApiEvent> events = eventService.findDueEvents();
        if (events.isEmpty()) {
            return;
        }
        events = prioritizeEventsForPriorityCards(events);
        log.info("WB events poll: получено событий к обработке {}", events.size());

        GroupedExecutionPlan executionPlan = buildGroupedExecutionPlan(events);
        logExecutionPlanAndPool("старт poll", executionPlan);

        int deferredCount = 0;
        int executedCount = 0;
        int skippedCount = 0;
        int timeoutCount = 0;
        int queueTotal = executionPlan.futures().size();
        List<CompletableFuture<EventExecutionOutcome>> futures = executionPlan.futures();
        for (int i = 0; i < queueTotal; i++) {
            CompletableFuture<EventExecutionOutcome> future = futures.get(i);
            WbApiEvent event = events.get(i);
            EventExecutionOutcome outcome = awaitOutcome(future, event, i, queueTotal);
            if (outcome == EventExecutionOutcome.TIMEOUT) {
                timeoutCount++;
                continue;
            }
            if (outcome == EventExecutionOutcome.DEFERRED_RATE_LIMIT) {
                deferredCount++;
            } else if (outcome == EventExecutionOutcome.EXECUTED) {
                executedCount++;
            } else if (outcome == EventExecutionOutcome.SKIPPED) {
                skippedCount++;
            }
        }
        log.info(
                "WB events poll: выполнено {}, отложено по rate-limit {}, пропущено {}, таймаут {} (всего выбрано {})",
                executedCount, deferredCount, skippedCount, timeoutCount, events.size()
        );
        logExecutorPoolState("конец poll");
    }

    private void logExecutionPlanAndPool(String phase, GroupedExecutionPlan plan) {
        log.info(
                "WB events poll: {} — план: событий {} (по одному на cabinet+type), сразу в пул {}, {}",
                phase,
                plan.futures().size(),
                plan.immediatePoolSubmits(),
                formatExecutorPoolState()
        );
    }

    private void logExecutorPoolState(String phase) {
        log.info("WB events poll: {} — пул cabinet-update: {}", phase, formatExecutorPoolState());
    }

    private String formatExecutorPoolState() {
        ThreadPoolExecutor threadPool = cabinetUpdateExecutor.getThreadPoolExecutor();
        return String.format(
                "active=%d, pool=%d, core=%d, max=%d, queue=%d, completed=%d",
                threadPool.getActiveCount(),
                threadPool.getPoolSize(),
                threadPool.getCorePoolSize(),
                threadPool.getMaximumPoolSize(),
                threadPool.getQueue().size(),
                threadPool.getCompletedTaskCount()
        );
    }

    /**
     * План async-выполнения: все выбранные события сразу в пул (параллельно).
     * Fair-poll уже гарантирует ≤1 событие на (cabinetId, eventType), поэтому цепочки не нужны.
     */
    private record GroupedExecutionPlan(
            List<CompletableFuture<EventExecutionOutcome>> futures,
            int immediatePoolSubmits
    ) {
    }

    /**
     * Все due-события из fair-poll отправляются в пул сразу и параллельно.
     * Следующее событие той же пары (cabinet, type) попадёт только в следующий poll.
     */
    private GroupedExecutionPlan buildGroupedExecutionPlan(List<WbApiEvent> events) {
        List<CompletableFuture<EventExecutionOutcome>> plan = new ArrayList<>(events.size());
        for (WbApiEvent event : events) {
            plan.add(CompletableFuture.supplyAsync(() -> executeSingle(event), cabinetUpdateExecutor));
        }
        return new GroupedExecutionPlan(plan, plan.size());
    }

    /**
     * Ожидает завершения async-задачи без лимита по времени.
     * Таймаут выполнения считается с {@code tryMarkRunning} внутри {@link #executeSingle}.
     */
    private EventExecutionOutcome awaitOutcome(
            CompletableFuture<EventExecutionOutcome> future,
            WbApiEvent event,
            int queueIndex,
            int queueTotal
    ) {
        String eventLabel = formatEventForLog(event, queueIndex, queueTotal);
        int awaitSeconds = Math.max(1, wbEventsProperties.getEventAwaitTimeoutSeconds());
        try {
            return future.get(awaitSeconds, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            log.warn("WB events poll: таймаут ожидания async-события {} с: {}", awaitSeconds, eventLabel);
            future.cancel(true);
            return EventExecutionOutcome.TIMEOUT;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("WB events poll: поток прерван при ожидании async-события: {}", eventLabel);
            future.cancel(true);
            return EventExecutionOutcome.INTERRUPTED;
        } catch (ExecutionException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            log.error("WB events poll: ошибка ожидания async-события ({}): {}", eventLabel, cause.getMessage(), cause);
            return EventExecutionOutcome.INTERRUPTED;
        } catch (CancellationException e) {
            log.warn("WB events poll: async-событие отменено (CancellationException): {}", eventLabel);
            return EventExecutionOutcome.INTERRUPTED;
        }
    }

    private String formatEventForLog(WbApiEvent event, int queueIndex, int queueTotal) {
        Long cabinetId = event.getCabinet() != null ? event.getCabinet().getId() : null;
        Set<Long> nmIds = extractNmIds(event);
        StringBuilder label = new StringBuilder();
        label.append("id=").append(event.getId());
        label.append(", type=").append(event.getEventType());
        if (cabinetId != null) {
            label.append(", cabinetId=").append(cabinetId);
        }
        if (nmIds.size() == 1) {
            label.append(", nmId=").append(nmIds.iterator().next());
        } else if (nmIds.size() > 1) {
            label.append(", nmIds=").append(nmIds.size());
        }
        if (event.getDedupKey() != null) {
            label.append(", dedupKey=").append(event.getDedupKey());
        }
        if (queueIndex >= 0 && queueTotal > 0) {
            label.append(", позиция=").append(queueIndex + 1).append("/").append(queueTotal);
        }
        if (event.getStatus() != null) {
            label.append(", status=").append(event.getStatus());
        }
        return label.toString();
    }

    private List<WbApiEvent> prioritizeEventsForPriorityCards(List<WbApiEvent> events) {
        Map<Long, Set<Long>> nmIdsByCabinet = collectNmIdsByCabinet(events);
        if (nmIdsByCabinet.isEmpty()) {
            return events;
        }

        Map<Long, Set<Long>> priorityNmIdsByCabinet = new HashMap<>();
        nmIdsByCabinet.forEach((cabinetId, nmIds) -> {
            List<Long> priorityNmIds = productCardRepository.findPriorityNmIdsByCabinetAndNmIdIn(cabinetId, nmIds.stream().toList());
            priorityNmIdsByCabinet.put(cabinetId, new HashSet<>(priorityNmIds));
        });

        // Сначала события по приоритетным карточкам; среди равных по этому признаку — меньший id раньше (FIFO по очереди постановки).
        return events.stream()
                .sorted(
                        Comparator.comparing((WbApiEvent event) -> isPriorityNmEvent(event, priorityNmIdsByCabinet))
                                .reversed()
                                .thenComparing(WbApiEvent::getId, Comparator.nullsLast(Comparator.naturalOrder()))
                )
                .toList();
    }

    private Map<Long, Set<Long>> collectNmIdsByCabinet(List<WbApiEvent> events) {
        Map<Long, Set<Long>> result = new HashMap<>();
        for (WbApiEvent event : events) {
            Long cabinetId = event.getCabinet() != null ? event.getCabinet().getId() : null;
            if (cabinetId == null) {
                continue;
            }
            Set<Long> nmIds = extractNmIds(event);
            if (nmIds.isEmpty()) {
                continue;
            }
            result.computeIfAbsent(cabinetId, ignored -> new HashSet<>()).addAll(nmIds);
        }
        return result;
    }

    private boolean isPriorityNmEvent(WbApiEvent event, Map<Long, Set<Long>> priorityNmIdsByCabinet) {
        Long cabinetId = event.getCabinet() != null ? event.getCabinet().getId() : null;
        if (cabinetId == null) {
            return false;
        }
        Set<Long> priorityNmIds = priorityNmIdsByCabinet.getOrDefault(cabinetId, Set.of());
        if (priorityNmIds.isEmpty()) {
            return false;
        }
        for (Long nmId : extractNmIds(event)) {
            if (priorityNmIds.contains(nmId)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Артикулы из payload (воронка — батч или legacy один nmId; остатки — один nmId).
     */
    private Set<Long> extractNmIds(WbApiEvent event) {
        try {
            if (event.getEventType() == WbApiEventType.ANALYTICS_SALES_FUNNEL_NMID) {
                WbAnalyticsSalesFunnelPayload payload =
                        eventService.readPayload(event, WbAnalyticsSalesFunnelPayload.class);
                return new HashSet<>(payload.resolvedNmIds());
            }
            if (event.getEventType() == WbApiEventType.STOCKS_BY_NMID) {
                WbStocksByNmIdPayload payload = eventService.readPayload(event, WbStocksByNmIdPayload.class);
                if (payload.nmId() != null) {
                    return Set.of(payload.nmId());
                }
            }
        } catch (Exception e) {
            log.warn(
                    "Не удалось извлечь nmId из payload события id={}, type={}: {}",
                    event.getId(),
                    event.getEventType(),
                    e.getMessage()
            );
        }
        return Set.of();
    }

    @Scheduled(fixedDelayString = "${app.wb-events.stuck-check-delay-ms}")
    @SchedulerLock(name = "wbApiEventDispatcherRecoverStuck", lockAtLeastFor = "PT1S", lockAtMostFor = "PT2M")
    public void recoverStuckRunning() {
        int recovered = eventService.recoverStuckRunningEvents(wbEventsProperties.getRunningTimeoutMinutes());
        if (recovered > 0) {
            log.warn("Автовосстановление WB событий: переведено из RUNNING в retry {}", recovered);
        }
    }

    private EventExecutionOutcome executeSingle(WbApiEvent event) {
        Long cabinetId = event.getCabinet() != null ? event.getCabinet().getId() : null;
        if (cabinetId != null) {
            MDC.put("cabinetTag", "[cabinet:" + cabinetId + "]");
        }
        int attemptCount = event.getAttemptCount() != null ? event.getAttemptCount() : 0;
        int maxAttempts = event.getMaxAttempts() != null ? event.getMaxAttempts() : 1;
        WbApiEventAttemptContext.set(attemptCount, maxAttempts, event.getId());
        ScheduledFuture<?> timeoutTask = null;
        try {
            if (!eventService.tryMarkRunning(event)) {
                return EventExecutionOutcome.SKIPPED;
            }
            timeoutTask = scheduleExecutionTimeout(event);
            return executeRunningEvent(event);
        } finally {
            WbApiEventAttemptContext.clear();
            clearExecutionTimeoutState(event.getId(), timeoutTask);
            MDC.remove("cabinetTag");
        }
    }

    private EventExecutionOutcome executeRunningEvent(WbApiEvent event) {
        if (isExecutionTimedOut(event.getId())) {
            return EventExecutionOutcome.TIMEOUT;
        }
        try {
            if (failFastIfApiKeyInvalid(event)) {
                return resolveOutcomeAfterRunning(event.getId(), EventExecutionOutcome.EXECUTED);
            }
            LocalDateTime deferUntil = rateLimitService.acquireOrDefer(event);
            if (deferUntil != null) {
                eventService.markFailed(
                        event,
                        WbApiEventExecutionResult.deferredScheduling(
                                "Rate limit по кабинету и endpoint: отложено до " + deferUntil,
                                deferUntil
                        )
                );
                return resolveOutcomeAfterRunning(event.getId(), EventExecutionOutcome.DEFERRED_RATE_LIMIT);
            }
            WbApiEventExecutor executor = applicationContext.getBean(event.getExecutorBeanName(), WbApiEventExecutor.class);
            WbApiEventExecutionResult result = executor.execute(event);
            long eventId = event.getId();
            if (result.success()) {
                eventService.markSuccessIfRunning(eventId);
                return resolveOutcomeAfterRunning(eventId, EventExecutionOutcome.EXECUTED);
            }
            if (result.deferUntil() != null) {
                eventService.markFailed(event, result);
                return resolveOutcomeAfterRunning(eventId, EventExecutionOutcome.DEFERRED_RATE_LIMIT);
            }
            eventService.markFailedIfRunning(eventId, result);
            return resolveOutcomeAfterRunning(eventId, EventExecutionOutcome.EXECUTED);
        } catch (WbRateLimitDeferException e) {
            eventService.markFailed(event, WbEventExecutionErrors.fromDeferException(e));
            return resolveOutcomeAfterRunning(event.getId(), EventExecutionOutcome.DEFERRED_RATE_LIMIT);
        } catch (Exception e) {
            WbRateLimitDeferException defer = WbRateLimitDeferException.findInChain(e);
            if (defer != null) {
                eventService.markFailed(event, WbEventExecutionErrors.fromDeferException(defer));
                return resolveOutcomeAfterRunning(event.getId(), EventExecutionOutcome.DEFERRED_RATE_LIMIT);
            }
            log.error("Ошибка выполнения WB API события id={}, type={}: {}", event.getId(), event.getEventType(), e.getMessage(), e);
            eventService.markFailedIfRunning(event.getId(), WbEventExecutionErrors.wrapDeferOrRetryable(e));
            return resolveOutcomeAfterRunning(event.getId(), EventExecutionOutcome.EXECUTED);
        }
    }

    /**
     * Кабинет с {@code is_valid=false}: не ходим в WB, событие → FAILED_FINAL, очередь снимаем.
     */
    private boolean failFastIfApiKeyInvalid(WbApiEvent event) {
        Cabinet cabinet = event.getCabinet();
        if (cabinet == null) {
            return false;
        }
        cabinetIntegrationMirrorService.overlayOntoCabinet(cabinet);
        if (!Boolean.FALSE.equals(cabinet.getIsValid())) {
            return false;
        }
        eventService.markFailed(
                event,
                WbApiEventExecutionResult.finalError(WbTokenAuthErrors.INVALID_KEY_USER_MESSAGE)
        );
        return true;
    }

    private EventExecutionOutcome resolveOutcomeAfterRunning(long eventId, EventExecutionOutcome outcome) {
        if (isExecutionTimedOut(eventId)) {
            return EventExecutionOutcome.TIMEOUT;
        }
        return outcome;
    }

    private ScheduledFuture<?> scheduleExecutionTimeout(WbApiEvent event) {
        int timeoutSeconds = Math.max(1, wbEventsProperties.getEventAwaitTimeoutSeconds());
        long eventId = event.getId();
        runningThreadsByEventId.put(eventId, Thread.currentThread());
        return executionTimeoutScheduler.schedule(
                () -> handleExecutionTimeout(event, timeoutSeconds),
                timeoutSeconds,
                TimeUnit.SECONDS
        );
    }

    private void handleExecutionTimeout(WbApiEvent event, int timeoutSeconds) {
        long eventId = event.getId();
        AtomicBoolean timedOut = executionTimedOutByEventId.computeIfAbsent(eventId, ignored -> new AtomicBoolean());
        if (!timedOut.compareAndSet(false, true)) {
            return;
        }
        Thread runningThread = runningThreadsByEventId.get(eventId);
        if (runningThread != null) {
            runningThread.interrupt();
        }
        boolean reverted = eventService.revertRunningAfterExecutionTimeout(eventId, timeoutSeconds);
        if (reverted) {
            log.error(
                    "WB event: таймаут выполнения (>{}с) с момента старта: {}",
                    timeoutSeconds,
                    formatEventForLog(event, -1, -1)
            );
        }
    }

    private void clearExecutionTimeoutState(long eventId, ScheduledFuture<?> timeoutTask) {
        runningThreadsByEventId.remove(eventId);
        executionTimedOutByEventId.remove(eventId);
        if (timeoutTask != null) {
            timeoutTask.cancel(false);
        }
    }

    private boolean isExecutionTimedOut(long eventId) {
        AtomicBoolean timedOut = executionTimedOutByEventId.get(eventId);
        return timedOut != null && timedOut.get();
    }

    private enum EventExecutionOutcome {
        EXECUTED,
        DEFERRED_RATE_LIMIT,
        SKIPPED,
        TIMEOUT,
        INTERRUPTED
    }

}
