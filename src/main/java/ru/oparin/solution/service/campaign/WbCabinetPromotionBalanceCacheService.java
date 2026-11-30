package ru.oparin.solution.service.campaign;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.oparin.solution.dto.analytics.manage.BalanceRefreshResponseDto;
import ru.oparin.solution.dto.analytics.manage.BalanceSourceOptionDto;
import ru.oparin.solution.dto.analytics.manage.BalanceSourcesResponseDto;
import ru.oparin.solution.dto.wb.WbPromotionBalanceResponse;
import ru.oparin.solution.exception.WbRateLimitDeferException;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.CabinetTokenType;
import ru.oparin.solution.model.WbApiEventType;
import ru.oparin.solution.model.WbCabinetPromotionBalanceCache;
import ru.oparin.solution.repository.WbCabinetPromotionBalanceCacheRepository;
import ru.oparin.solution.service.CabinetIntegrationMirrorService;
import ru.oparin.solution.service.CabinetService;
import ru.oparin.solution.service.WbCabinetCurrencyService;
import ru.oparin.solution.service.events.WbEventRateLimitService;
import ru.oparin.solution.service.wb.WbPromotionApiClient;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * Кэш баланса продвижения WB по кабинету с соблюдением лимитов API.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WbCabinetPromotionBalanceCacheService {

    private final WbCabinetPromotionBalanceCacheRepository cacheRepository;
    private final CabinetService cabinetService;
    private final WbPromotionApiClient promotionApiClient;
    private final WbEventRateLimitService rateLimitService;
    private final WbCabinetCurrencyService cabinetCurrencyService;
    private final CabinetIntegrationMirrorService cabinetIntegrationMirrorService;

    /**
     * Без readOnly: при пустом кэше идёт запрос в WB и результат сохраняется в БД.
     */
    @Transactional
    public BalanceSourcesResponseDto getBalanceSources(Long cabinetId, boolean tryRefreshIfMissing) {
        BalanceRefreshResponseDto result = resolveSources(cabinetId, tryRefreshIfMissing, false);
        return result.getSources();
    }

    @Transactional
    public BalanceRefreshResponseDto refreshBalance(Long cabinetId) {
        return resolveSources(cabinetId, true, true);
    }

    /**
     * Текущий кэш баланса кабинета (без обращения к WB).
     */
    @Transactional(readOnly = true)
    public Optional<WbCabinetPromotionBalanceCache> findCache(Long cabinetId) {
        return cacheRepository.findById(cabinetId);
    }

    /**
     * Обновляет кэш баланса, если он устарел (перед deposit с промо).
     * Ошибки и лимиты WB не пробрасываются — deposit может пойти с устаревшим кэшем и откатом без промо.
     */
    @Transactional
    public void refreshBalanceIfStale(Cabinet cabinet) {
        if (cabinet == null || cabinet.getId() == null) {
            return;
        }
        Long cabinetId = cabinet.getId();
        CabinetTokenType tokenType = resolveTokenType(cabinet);
        Optional<WbCabinetPromotionBalanceCache> cached = cacheRepository.findById(cabinetId);
        if (cached.isPresent() && isCacheFresh(cached.get(), tokenType)) {
            return;
        }
        try {
            refreshBalance(cabinetId);
        } catch (Exception e) {
            log.debug("Не удалось обновить баланс перед deposit cabinetId={}: {}", cabinetId, e.getMessage());
        }
    }

    /**
     * Сбрасывает промо в кэше после отказа WB (чтобы не повторять неверный cashback_percent).
     */
    @Transactional
    public void clearPromoCashback(Long cabinetId) {
        if (cabinetId == null) {
            return;
        }
        cacheRepository.findById(cabinetId).ifPresent(cache -> {
            if ((cache.getCashbackRub() != null && cache.getCashbackRub() > 0)
                    || cache.getCashbackPercent() != null) {
                cache.setCashbackRub(0);
                cache.setCashbackPercent(null);
                cacheRepository.save(cache);
                log.info("Промо-бонусы сброшены в кэше баланса cabinetId={} после ошибки deposit", cabinetId);
            }
        });
    }

    private BalanceRefreshResponseDto resolveSources(Long cabinetId, boolean tryRefreshIfMissing, boolean forceRefresh) {
        Cabinet cabinet = cabinetService.findById(cabinetId)
                .orElseThrow(() -> new IllegalArgumentException("Кабинет не найден"));
        if (cabinet.getApiKey() == null || cabinet.getApiKey().isBlank()) {
            return BalanceRefreshResponseDto.builder()
                    .sources(emptySources(null, false))
                    .refreshed(false)
                    .stale(true)
                    .message("API-ключ кабинета не задан")
                    .build();
        }

        Optional<WbCabinetPromotionBalanceCache> cached = cacheRepository.findById(cabinetId);
        CabinetTokenType tokenType = resolveTokenType(cabinet);

        if (!forceRefresh && cached.isPresent()) {
            boolean stale = !isCacheFresh(cached.get(), tokenType);
            return toRefreshResponse(cached.get(), false, stale, null, null);
        }
        if (!forceRefresh && !tryRefreshIfMissing) {
            return BalanceRefreshResponseDto.builder()
                    .sources(emptySources(null, true))
                    .refreshed(false)
                    .stale(true)
                    .message("Баланс ещё не загружался")
                    .build();
        }

        LocalDateTime deferUntil = rateLimitService.peekDeferUntil(cabinetId, WbApiEventType.PROMOTION_BALANCE, tokenType);
        if (deferUntil != null) {
            long sec = Math.max(1, Duration.between(LocalDateTime.now(), deferUntil).getSeconds());
            if (cached.isPresent()) {
                return toRefreshResponse(cached.get(), false, true, sec,
                        "Следующее обновление баланса будет доступно через " + formatSeconds(sec));
            }
            return BalanceRefreshResponseDto.builder()
                    .sources(emptySources(null, true))
                    .refreshed(false)
                    .stale(true)
                    .nextAvailableInSeconds(sec)
                    .message("Лимит WB: повторите через " + formatSeconds(sec))
                    .build();
        }

        try {
            WbPromotionBalanceResponse balance = promotionApiClient.getBalance(cabinet.getApiKey());
            WbCabinetPromotionBalanceCache saved = saveCache(cabinetId, balance, null);
            if (balance != null && balance.getCurrency() != null) {
                cabinetCurrencyService.applyCurrency(cabinetId, balance.getCurrency());
            }
            return toRefreshResponse(saved, true, false, null, null);
        } catch (WbRateLimitDeferException e) {
            long sec = Math.max(1, Duration.between(LocalDateTime.now(), e.getDeferUntil()).getSeconds());
            if (cached.isPresent()) {
                return toRefreshResponse(cached.get(), false, true, sec,
                        "Лимит WB: повторите через " + formatSeconds(sec));
            }
            return BalanceRefreshResponseDto.builder()
                    .sources(emptySources(null, true))
                    .refreshed(false)
                    .stale(true)
                    .nextAvailableInSeconds(sec)
                    .message("Лимит WB: повторите через " + formatSeconds(sec))
                    .build();
        } catch (Exception e) {
            if (cached.isPresent()) {
                return toRefreshResponse(cached.get(), false, true, null, e.getMessage());
            }
            return BalanceRefreshResponseDto.builder()
                    .sources(emptySources(null, true))
                    .refreshed(false)
                    .stale(true)
                    .message(e.getMessage())
                    .build();
        }
    }

    private boolean isCacheFresh(WbCabinetPromotionBalanceCache cache, CabinetTokenType tokenType) {
        if (cache.getFetchedAt() == null) {
            return false;
        }
        long delayMs = WbApiEventType.PROMOTION_BALANCE.getRequestDelayMs(tokenType);
        return cache.getFetchedAt().plusNanos(delayMs * 1_000_000L).isAfter(LocalDateTime.now());
    }

    /** Сохраняет ответ WB в {@code wb_cabinet_promotion_balance_cache}. */
    private WbCabinetPromotionBalanceCache saveCache(Long cabinetId, WbPromotionBalanceResponse balance, String error) {
        WbCabinetPromotionBalanceCache entity = cacheRepository.findById(cabinetId)
                .orElseGet(() -> WbCabinetPromotionBalanceCache.builder().cabinetId(cabinetId).build());
        if (balance != null) {
            entity.setBalanceRub(balance.getBalance() != null ? balance.getBalance() : 0);
            entity.setNetRub(balance.getNet() != null ? balance.getNet() : 0);
            entity.setBonusRub(balance.resolveBonusRub());
            entity.setCashbackRub(balance.resolveCashbackRub());
            entity.setCashbackPercent(balance.resolveCashbackPercent());
            entity.setFetchedAt(LocalDateTime.now());
            entity.setFetchError(null);
            log.info(
                    "Баланс WB сохранён: cabinetId={}, счёт={}, баланс={}, бонусы={}, промо={} (до {}%)",
                    cabinetId,
                    entity.getBalanceRub(),
                    entity.getNetRub(),
                    entity.getBonusRub(),
                    entity.getCashbackRub(),
                    entity.getCashbackPercent()
            );
        } else {
            entity.setFetchError(error);
        }
        return cacheRepository.save(entity);
    }

    private BalanceRefreshResponseDto toRefreshResponse(
            WbCabinetPromotionBalanceCache cache,
            boolean refreshed,
            boolean stale,
            Long nextAvailableInSeconds,
            String message
    ) {
        return BalanceRefreshResponseDto.builder()
                .sources(mapSources(cache, stale))
                .refreshed(refreshed)
                .stale(stale)
                .fetchedAt(cache.getFetchedAt())
                .nextAvailableInSeconds(nextAvailableInSeconds)
                .message(message)
                .build();
    }

    private BalanceSourcesResponseDto mapSources(WbCabinetPromotionBalanceCache cache, boolean stale) {
        int cashbackRub = cache.getCashbackRub() != null ? cache.getCashbackRub() : 0;
        Integer cashbackPercent = cache.getCashbackPercent();
        // Промо (cashbacks) в API WB списываются только с type 0/1, не с type 3 (bonus).
        boolean showPromo = cashbackRub > 0 && cashbackPercent != null && cashbackPercent > 0;

        List<BalanceSourceOptionDto> sources = new ArrayList<>();
        sources.add(BalanceSourceOptionDto.builder()
                .type(0)
                .label("Счёт")
                .availableRub(cache.getBalanceRub() != null ? cache.getBalanceRub() : 0)
                .cashbackRub(showPromo ? cashbackRub : null)
                .cashbackPercent(showPromo ? cashbackPercent : null)
                .build());
        sources.add(BalanceSourceOptionDto.builder()
                .type(1)
                .label("Баланс")
                .availableRub(cache.getNetRub() != null ? cache.getNetRub() : 0)
                .cashbackRub(showPromo ? cashbackRub : null)
                .cashbackPercent(showPromo ? cashbackPercent : null)
                .build());
        sources.add(BalanceSourceOptionDto.builder()
                .type(3)
                .label("Бонусы")
                .availableRub(cache.getBonusRub() != null ? cache.getBonusRub() : 0)
                .build());
        return BalanceSourcesResponseDto.builder()
                .sources(sources)
                .fetchedAt(cache.getFetchedAt())
                .stale(stale)
                .build();
    }

    private BalanceSourcesResponseDto emptySources(LocalDateTime fetchedAt, boolean stale) {
        return BalanceSourcesResponseDto.builder()
                .sources(List.of())
                .fetchedAt(fetchedAt)
                .stale(stale)
                .build();
    }

    private static String formatSeconds(long seconds) {
        if (seconds >= 3600) {
            return (seconds / 3600) + " ч";
        }
        if (seconds >= 60) {
            return (seconds / 60) + " мин";
        }
        return seconds + " с";
    }

    /**
     * {@code tokenType} — transient; без overlay из integrations остаётся BASIC.
     */
    private CabinetTokenType resolveTokenType(Cabinet cabinet) {
        cabinetIntegrationMirrorService.overlayOntoCabinet(cabinet);
        return CabinetTokenType.effective(cabinet.getTokenType());
    }
}
