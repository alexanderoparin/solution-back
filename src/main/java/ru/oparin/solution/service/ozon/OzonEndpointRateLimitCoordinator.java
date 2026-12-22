package ru.oparin.solution.service.ozon;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;
import ru.oparin.solution.exception.OzonRateLimitDeferException;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Locale;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Учёт лимитов Ozon по паре «Client-Id + endpoint».
 * После 2xx — минимальный spacing; на 429 — пауза по Retry-After или fallback.
 * Для {@code /v1/analytics/data}: 60 с на Client-Id, не больше одного запроса в полёте
 * и 1 с между запросами на весь процесс.
 * Короткие ожидания — sleep в потоке; длинные — {@link OzonRateLimitDeferException}.
 */
@Component
@Slf4j
public class OzonEndpointRateLimitCoordinator {

    private static final long SHORT_SLOT_WAIT_BUDGET_MS = 5_000L;
    private static final long DEFAULT_429_BACKOFF_MS = 60_000L;
    private static final String ANALYTICS_PATH_SUFFIX = "/v1/analytics/data";

    private final long successSpacingMs;
    private final long analyticsSpacingMs;
    private final long analyticsGlobalSpacingMs;
    private final ConcurrentMap<String, RateSlot> slots = new ConcurrentHashMap<>();
    private final RateSlot analyticsGlobalSlot = new RateSlot();
    private final AtomicBoolean analyticsInFlight = new AtomicBoolean(false);
    private final ThreadLocal<Boolean> analyticsLeaseHeld = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public OzonEndpointRateLimitCoordinator(
            @Value("${app.ozon-events.success-spacing-ms:250}") long successSpacingMs,
            @Value("${app.ozon-events.analytics-spacing-ms:60000}") long analyticsSpacingMs,
            @Value("${app.ozon-events.analytics-global-spacing-ms:1000}") long analyticsGlobalSpacingMs
    ) {
        this.successSpacingMs = Math.max(0L, successSpacingMs);
        this.analyticsSpacingMs = Math.max(1_000L, analyticsSpacingMs);
        this.analyticsGlobalSpacingMs = Math.max(0L, analyticsGlobalSpacingMs);
    }

    /**
     * Ключ endpoint: host + path (без query).
     */
    public static String endpointKeyFromUrl(String url) {
        if (url == null || url.isBlank()) {
            return "";
        }
        try {
            URI u = URI.create(url.trim());
            String host = u.getHost() != null ? u.getHost().toLowerCase(Locale.ROOT) : "";
            String path = u.getPath();
            if (path == null || path.isBlank()) {
                path = "/";
            }
            return host + path;
        } catch (IllegalArgumentException e) {
            return url;
        }
    }

    /**
     * Пауза между запросами аналитики одного Client-Id.
     *
     * @return интервал в миллисекундах
     */
    public long getAnalyticsSpacingMs() {
        return analyticsSpacingMs;
    }

    /**
     * Ждёт слот или откладывает событие при длинной паузе.
     */
    public void beforeRequest(String clientId, String endpointKey) {
        if (clientId == null || clientId.isBlank() || endpointKey == null || endpointKey.isBlank()) {
            return;
        }
        if (isAnalyticsEndpoint(endpointKey)) {
            acquireAnalytics(clientId, endpointKey);
            return;
        }
        RateSlot slot = slots.computeIfAbsent(slotKey(clientId, endpointKey), k -> new RateSlot());
        waitForSlot(slot, endpointKey);
    }

    /**
     * Обновляет слот после ответа HTTP.
     */
    public void afterResponse(String clientId, String endpointKey, int httpStatus, HttpHeaders headers) {
        if (clientId == null || clientId.isBlank() || endpointKey == null || endpointKey.isBlank()) {
            return;
        }
        RateSlot slot = slots.computeIfAbsent(slotKey(clientId, endpointKey), k -> new RateSlot());
        long now = System.currentTimeMillis();
        if (httpStatus == 429) {
            long backoffMs = parseRetryAfterMs(headers).orElse(DEFAULT_429_BACKOFF_MS);
            long minBackoffMs = isAnalyticsEndpoint(endpointKey) ? analyticsSpacingMs : 1_000L;
            slot.setNextAllowedAtMs(now + Math.max(minBackoffMs, backoffMs));
            return;
        }
        if (httpStatus >= 200 && httpStatus < 300) {
            long spacingMs = isAnalyticsEndpoint(endpointKey) ? analyticsSpacingMs : successSpacingMs;
            if (spacingMs > 0) {
                slot.setNextAllowedAtMs(Math.max(slot.getNextAllowedAtMs(), now + spacingMs));
            }
        }
    }

    /**
     * Освобождает глобальный слот аналитики после завершения HTTP-вызова.
     *
     * @param endpointKey ключ endpoint текущего запроса
     */
    public void releaseRequest(String endpointKey) {
        if (!Boolean.TRUE.equals(analyticsLeaseHeld.get())) {
            return;
        }
        analyticsLeaseHeld.remove();
        long now = System.currentTimeMillis();
        if (analyticsGlobalSpacingMs > 0) {
            analyticsGlobalSlot.setNextAllowedAtMs(
                    Math.max(analyticsGlobalSlot.getNextAllowedAtMs(), now + analyticsGlobalSpacingMs));
        }
        analyticsInFlight.set(false);
        log.debug("Ozon analytics lease released: endpointKey={}", endpointKey);
    }

    /**
     * Момент, не раньше которого можно повторить запрос с учётом Retry-After.
     *
     * @param headers заголовки ответа 429
     * @return время следующей попытки
     */
    public LocalDateTime deferUntilAfter429(HttpHeaders headers) {
        long backoffMs = parseRetryAfterMs(headers).orElse(DEFAULT_429_BACKOFF_MS);
        long waitMs = Math.max(analyticsSpacingMs, backoffMs);
        return LocalDateTime.ofInstant(Instant.ofEpochMilli(System.currentTimeMillis() + waitMs), ZoneId.systemDefault());
    }

    /**
     * {@code true}, если ключ относится к {@code /v1/analytics/data}.
     */
    public static boolean isAnalyticsEndpoint(String endpointKey) {
        return endpointKey != null && endpointKey.endsWith(ANALYTICS_PATH_SUFFIX);
    }

    private void acquireAnalytics(String clientId, String endpointKey) {
        RateSlot clientSlot = slots.computeIfAbsent(slotKey(clientId, endpointKey), k -> new RateSlot());
        long shortWaitBudgetUntil = System.currentTimeMillis() + SHORT_SLOT_WAIT_BUDGET_MS;
        while (true) {
            waitForSlot(clientSlot, endpointKey);
            waitForSlot(analyticsGlobalSlot, endpointKey);
            if (analyticsInFlight.compareAndSet(false, true)) {
                long now = System.currentTimeMillis();
                if (clientSlot.getNextAllowedAtMs() > now || analyticsGlobalSlot.getNextAllowedAtMs() > now) {
                    analyticsInFlight.set(false);
                    continue;
                }
                analyticsLeaseHeld.set(Boolean.TRUE);
                return;
            }
            long now = System.currentTimeMillis();
            if (now >= shortWaitBudgetUntil) {
                throw OzonRateLimitDeferException.untilEpochMilli(
                        "Лимит Ozon API: analytics/data уже выполняется, следующий запрос позже.",
                        now + Math.max(analyticsGlobalSpacingMs, 1_000L)
                );
            }
            sleepQuietly(50L, now + Math.max(analyticsGlobalSpacingMs, 1_000L));
        }
    }

    private void waitForSlot(RateSlot slot, String endpointKey) {
        long shortWaitBudgetUntil = System.currentTimeMillis() + SHORT_SLOT_WAIT_BUDGET_MS;
        while (true) {
            long until = slot.getNextAllowedAtMs();
            long now = System.currentTimeMillis();
            if (until <= now) {
                return;
            }
            long waitMs = until - now;
            if (now >= shortWaitBudgetUntil || waitMs > SHORT_SLOT_WAIT_BUDGET_MS) {
                log.debug("Ozon endpoint defer: endpointKey={}, waitMs={}", endpointKey, waitMs);
                throw OzonRateLimitDeferException.untilEpochMilli(
                        "Лимит Ozon API: следующий запрос не раньше указанного времени.",
                        until
                );
            }
            long sleepMs = Math.max(1L, Math.min(waitMs, shortWaitBudgetUntil - now));
            log.debug("Ozon endpoint short slot wait: endpointKey={}, sleepMs={}", endpointKey, sleepMs);
            sleepQuietly(sleepMs, until);
        }
    }

    private static void sleepQuietly(long sleepMs, long deferUntilEpochMs) {
        try {
            Thread.sleep(sleepMs);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw OzonRateLimitDeferException.untilEpochMilli(
                    "Ожидание лимита Ozon прервано",
                    deferUntilEpochMs
            );
        }
    }

    private static java.util.OptionalLong parseRetryAfterMs(HttpHeaders headers) {
        if (headers == null) {
            return java.util.OptionalLong.empty();
        }
        String retryAfter = headers.getFirst(HttpHeaders.RETRY_AFTER);
        if (retryAfter == null || retryAfter.isBlank()) {
            return java.util.OptionalLong.empty();
        }
        try {
            long seconds = Long.parseLong(retryAfter.trim());
            if (seconds > 0) {
                return java.util.OptionalLong.of(seconds * 1_000L);
            }
        } catch (NumberFormatException ignored) {
            // Retry-After может быть HTTP-date — игнорируем, используем fallback
        }
        return java.util.OptionalLong.empty();
    }

    private static String slotKey(String clientId, String endpointKey) {
        return clientId.trim() + "|" + endpointKey;
    }

    private static final class RateSlot {
        private final AtomicLong nextAllowedAtMs = new AtomicLong(0);

        long getNextAllowedAtMs() {
            return nextAllowedAtMs.get();
        }

        void setNextAllowedAtMs(long value) {
            nextAllowedAtMs.updateAndGet(prev -> Math.max(prev, value));
        }
    }
}
