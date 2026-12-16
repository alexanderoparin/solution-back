package ru.oparin.solution.service.sync;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import ru.oparin.solution.dto.wb.WbOrdersResponse;
import ru.oparin.solution.dto.wb.WbProductPricesRequest;
import ru.oparin.solution.dto.wb.WbProductPricesResponse;
import ru.oparin.solution.exception.WbApiUnauthorizedScopeException;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.WbApiBaseUrl;
import ru.oparin.solution.model.WbProductCard;
import ru.oparin.solution.model.WbProductPriceHistory;
import ru.oparin.solution.repository.WbProductCardRepository;
import ru.oparin.solution.service.CabinetScopeStatusService;
import ru.oparin.solution.service.WbProductPriceService;
import ru.oparin.solution.service.wb.WbApiCategory;
import ru.oparin.solution.service.wb.WbOrdersApiClient;
import ru.oparin.solution.service.wb.WbProductsApiClient;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.UnknownHostException;
import java.time.LocalDate;
import java.util.*;
import java.util.stream.Collectors;

/**
 * Синхронизация цен товаров и СПП (скидка постоянного покупателя) из заказов WB с БД.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WbProductPricesSyncService {

    private static final int PRICES_BATCH_SIZE = 1000;

    private final WbProductCardRepository productCardRepository;
    private final WbProductPriceService productPriceService;
    private final WbProductsApiClient productsApiClient;
    private final WbOrdersApiClient ordersApiClient;
    private final CabinetScopeStatusService cabinetScopeStatusService;

    /**
     * Загружает цены товаров кабинета за вчерашнюю дату из WB API и сохраняет в БД.
     *
     * @param cabinet кабинет, для которого загружаются цены
     * @param apiKey  API-ключ WB для доступа к discounts-prices-api
     */
    public void updateProductPrices(Cabinet cabinet, String apiKey) {
        LocalDate date = LocalDate.now().minusDays(1);
        log.info("Начало загрузки цен товаров за дату {} для кабинета (ID: {})", date, cabinet.getId());

        try {
            List<Long> nmIds = getDistinctNmIdsForCabinet(cabinet.getId());
            if (nmIds.isEmpty()) {
                log.info("У кабинета (ID: {}) нет карточек товаров для загрузки цен", cabinet.getId());
                return;
            }

            Set<Long> existingNmIds = getExistingNmIdsForDate(nmIds, date, cabinet.getId());
            List<Long> nmIdsToLoad = nmIds.stream()
                    .filter(nmId -> !existingNmIds.contains(nmId))
                    .toList();
            if (nmIdsToLoad.isEmpty()) {
                log.info("Цены за дату {} уже загружены для всех товаров кабинета (ID: {}). Пропускаем.", date, cabinet.getId());
                return;
            }

            log.info("Найдено {} товаров для загрузки цен у кабинета (ID: {}). Уже загружено: {}, требуется: {}",
                    nmIds.size(), cabinet.getId(), existingNmIds.size(), nmIdsToLoad.size());

            loadPricesInBatches(cabinet, apiKey, date, nmIdsToLoad);
            log.info("Завершена загрузка цен товаров за дату {} для кабинета (ID: {})", date, cabinet.getId());
            cabinetScopeStatusService.recordSuccess(cabinet.getId(), WbApiCategory.PRICES_AND_DISCOUNTS);
        } catch (WbApiUnauthorizedScopeException e) {
            handleWbUnauthorizedScope(cabinet, e);
        } catch (ResourceAccessException e) {
            handleResourceAccessError(cabinet, e, "загрузка цен товаров");
        } catch (Exception e) {
            log.error("Ошибка при загрузке цен товаров для кабинета (ID: {}): {}", cabinet.getId(), e.getMessage(), e);
        }
    }

    /**
     * Обновляет СПП из заказов WB за вчерашнюю дату.
     * По каждому артикулу сохраняется средний {@code spp} (%) по всем заказам за день, до сотых.
     *
     * @param cabinet кабинет, для которого обновляется СПП
     * @param apiKey  API-ключ WB для доступа к API заказов
     */
    public void updateSppFromOrders(Cabinet cabinet, String apiKey) {
        LocalDate date = LocalDate.now().minusDays(1);
        log.info("Начало обновления СПП из заказов за дату {} для кабинета (ID: {})", date, cabinet.getId());

        try {
            List<WbOrdersResponse.Order> orders = ordersApiClient.getOrders(apiKey, date, 1);
            if (orders == null || orders.isEmpty()) {
                log.info("Не найдено заказов за дату {} для кабинета (ID: {}). Пропускаем обновление СПП.", date, cabinet.getId());
                return;
            }

            log.info("Получено заказов за дату {}: {} для кабинета (ID: {})", date, orders.size(), cabinet.getId());

            SppExtractionResult sppResult = extractSppByNmIdFromOrders(orders);
            logVaryingSppIfAny(sppResult.sppValuesByNmId(), sppResult.sppAverageByNmId(), date);

            if (sppResult.sppAverageByNmId().isEmpty()) {
                log.warn("Не найдено валидных данных СПП в заказах за дату {} для кабинета (ID: {})", date, cabinet.getId());
                return;
            }

            log.info("Найдено {} уникальных артикулов с данными СПП для обновления", sppResult.sppAverageByNmId().size());
            productPriceService.updateSppDiscount(sppResult.sppAverageByNmId(), date, cabinet.getId());
            log.info("Завершено обновление СПП из заказов за дату {} для кабинета (ID: {})", date, cabinet.getId());
            cabinetScopeStatusService.recordSuccess(cabinet.getId(), WbApiCategory.STATISTICS);
        } catch (WbApiUnauthorizedScopeException e) {
            handleWbUnauthorizedScope(cabinet, e);
        } catch (Exception e) {
            log.error("Ошибка при обновлении СПП из заказов для кабинета (ID: {}): {}", cabinet.getId(), e.getMessage(), e);
        }
    }

    /**
     * Загружает цены для конкретного батча nmIds одним HTTP-запросом.
     */
    public void loadPricesBatch(Cabinet cabinet, String apiKey, LocalDate date, List<Long> nmIdsBatch) {
        if (nmIdsBatch == null || nmIdsBatch.isEmpty()) {
            return;
        }
        WbProductPricesRequest request = WbProductPricesRequest.builder().nmList(nmIdsBatch).build();
        WbProductPricesResponse response = productsApiClient.getProductPrices(apiKey, request);
        productPriceService.savePrices(response, date, cabinet);
    }

    /**
     * Все батчи цен по кабинету за «вчера», затем обновление СПП из заказов за ту же дату.
     * Используется одним событием очереди, чтобы СПП не выполнялось до сохранения цен.
     */
    public void loadPriceBatchesThenSppFromOrders(Cabinet cabinet, String apiKey) {
        List<Long> nmIds = getDistinctNmIdsForCabinet(cabinet.getId());
        LocalDate date = LocalDate.now().minusDays(1);
        if (nmIds.isEmpty()) {
            log.info("У кабинета (ID: {}) нет карточек для загрузки цен; выполняем только обновление СПП за {}", cabinet.getId(), date);
            updateSppFromOrders(cabinet, apiKey);
            return;
        }
        log.info("Загрузка цен батчами ({} nmId) затем СПП за {} кабинет (ID: {})", nmIds.size(), date, cabinet.getId());
        loadPricesInBatches(cabinet, apiKey, date, nmIds);
        updateSppFromOrders(cabinet, apiKey);
    }

    private List<Long> getDistinctNmIdsForCabinet(Long cabinetId) {
        List<WbProductCard> productCards = productCardRepository.findByCabinet_Id(cabinetId);
        return productCards.stream()
                .map(WbProductCard::getNmId)
                .filter(Objects::nonNull)
                .distinct()
                .toList();
    }

    private Set<Long> getExistingNmIdsForDate(List<Long> nmIds, LocalDate date, Long cabinetId) {
        List<WbProductPriceHistory> existingPrices = productPriceService.getPricesByNmIdsAndDate(nmIds, date, cabinetId);
        return existingPrices.stream()
                .map(WbProductPriceHistory::getNmId)
                .collect(Collectors.toSet());
    }

    private void loadPricesInBatches(Cabinet cabinet, String apiKey, LocalDate date, List<Long> nmIdsToLoad) {
        List<List<Long>> batches = partition(nmIdsToLoad, PRICES_BATCH_SIZE);
        log.info("Разбито на {} батчей для загрузки цен", batches.size());

        for (int i = 0; i < batches.size(); i++) {
            List<Long> batch = batches.get(i);
            log.info("Загрузка цен для батча {}/{} ({} товаров)", i + 1, batches.size(), batch.size());

            try {
                WbProductPricesRequest request = WbProductPricesRequest.builder().nmList(batch).build();
                WbProductPricesResponse response = productsApiClient.getProductPrices(apiKey, request);
                productPriceService.savePrices(response, date, cabinet);
            } catch (WbApiUnauthorizedScopeException e) {
                handleWbUnauthorizedScope(cabinet, e);
                break;
            } catch (ResourceAccessException e) {
                handleResourceAccessError(cabinet, e, "загрузка цен для батча " + (i + 1) + "/" + batches.size());
            } catch (Exception e) {
                log.error("Ошибка при загрузке цен для батча {}/{}: {}", i + 1, batches.size(), e.getMessage(), e);
            }
        }
    }

    /**
     * По каждому nmId считает средний СПП (%) по всем заказам за день, округление до сотых.
     */
    private static SppExtractionResult extractSppByNmIdFromOrders(List<WbOrdersResponse.Order> orders) {
        Map<Long, List<BigDecimal>> sppSamplesByNmId = new HashMap<>();

        for (WbOrdersResponse.Order order : orders) {
            if (order.getNmId() != null && order.getSpp() != null) {
                sppSamplesByNmId.computeIfAbsent(order.getNmId(), ignored -> new ArrayList<>()).add(order.getSpp());
            }
        }

        Map<Long, BigDecimal> sppAverageByNmId = new HashMap<>();
        Map<Long, Set<BigDecimal>> sppValuesByNmId = new HashMap<>();
        for (Map.Entry<Long, List<BigDecimal>> entry : sppSamplesByNmId.entrySet()) {
            List<BigDecimal> samples = entry.getValue();
            BigDecimal sum = BigDecimal.ZERO;
            Set<BigDecimal> distinct = new HashSet<>();
            for (BigDecimal spp : samples) {
                sum = sum.add(spp);
                distinct.add(spp);
            }
            BigDecimal averagePercent = sum.divide(
                    BigDecimal.valueOf(samples.size()),
                    2,
                    RoundingMode.HALF_UP
            );
            sppAverageByNmId.put(entry.getKey(), averagePercent);
            sppValuesByNmId.put(entry.getKey(), distinct);
        }

        return new SppExtractionResult(sppAverageByNmId, sppValuesByNmId);
    }

    private static void logVaryingSppIfAny(
            Map<Long, Set<BigDecimal>> sppValuesByNmId,
            Map<Long, BigDecimal> sppAverageByNmId,
            LocalDate date) {
        for (Map.Entry<Long, Set<BigDecimal>> entry : sppValuesByNmId.entrySet()) {
            if (entry.getValue().size() > 1) {
                log.info(
                        "Разные значения СПП для товара nmId={} за дату {}: {}. Сохраняется среднее: {}",
                        entry.getKey(),
                        date,
                        entry.getValue(),
                        sppAverageByNmId.get(entry.getKey())
                );
            }
        }
    }

    private void handleWbUnauthorizedScope(Cabinet cabinet, WbApiUnauthorizedScopeException e) {
        cabinetScopeStatusService.recordFailure(cabinet.getId(), e.getCategory(), e.getMessage());
        log.warn("Для кабинета {} нет доступа к категории WB API: {}. Проверьте настройки токена в ЛК продавца.",
                cabinet.getId(), e.getCategory().getDisplayName());
    }

    private static void handleResourceAccessError(Cabinet cabinet, ResourceAccessException e, String context) {
        if (e.getCause() instanceof UnknownHostException) {
            log.error("Ошибка при {} для кабинета (ID: {}): не удалось разрешить хост WB API (DNS). Проверьте доступность {} и настройки DNS на сервере.",
                    context, cabinet.getId(), WbApiBaseUrl.DISCOUNTS_PRICES.getHost());
        } else {
            log.error("Ошибка при {} для кабинета (ID: {}): {}", context, cabinet.getId(), e.getMessage(), e);
        }
    }

    private static <T> List<List<T>> partition(List<T> list, int batchSize) {
        List<List<T>> batches = new ArrayList<>();
        for (int i = 0; i < list.size(); i += batchSize) {
            int end = Math.min(i + batchSize, list.size());
            batches.add(new ArrayList<>(list.subList(i, end)));
        }
        return batches;
    }

    private record SppExtractionResult(
            Map<Long, BigDecimal> sppAverageByNmId,
            Map<Long, Set<BigDecimal>> sppValuesByNmId
    ) {}
}
