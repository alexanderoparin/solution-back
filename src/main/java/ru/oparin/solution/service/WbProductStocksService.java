package ru.oparin.solution.service;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.client.ResourceAccessException;
import ru.oparin.solution.dto.wb.WbStocksSizesRequest;
import ru.oparin.solution.dto.wb.WbStocksSizesResponse;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.WbApiBaseUrl;
import ru.oparin.solution.model.WbProductBarcode;
import ru.oparin.solution.model.WbProductStock;
import ru.oparin.solution.repository.WbProductBarcodeRepository;
import ru.oparin.solution.repository.WbProductStockRepository;
import ru.oparin.solution.service.wb.WbStocksApiClient;

import java.net.UnknownHostException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * Сервис для работы с остатками товаров на складах WB.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WbProductStocksService {

    private static final String STOCK_TYPE_WB = "wb";
    private static final String ORDER_FIELD_STOCK_COUNT = "stockCount";
    private static final String ORDER_MODE_ASC = "asc";
    private static final long DEFAULT_STOCK_COUNT = 0L;
    private static final String WB_ANALYTICS_HOST = WbApiBaseUrl.ANALYTICS.getHost();

    private final WbStocksApiClient stocksApiClient;
    private final WbProductStockRepository stockRepository;
    private final WbProductBarcodeRepository barcodeRepository;
    private final WbWarehouseService warehouseService;

    /**
     * self-proxy, чтобы вызовы @Transactional методов не обходили Spring proxy
     * (самовызов внутри этого же бина).
     */
    @Lazy
    @Autowired
    private WbProductStocksService self;

    @PersistenceContext
    private EntityManager entityManager;

    /**
     * Получает и сохраняет остатки товаров по размерам на складах WB.
     * Данные перезаписываются каждый день, время записи фиксируется в created_at и updated_at.
     *
     * @param apiKey API ключ продавца (токен для категории "Аналитика")
     * @param nmId артикул товара (nmID)
     * @return ответ с остатками товаров по размерам
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WbStocksSizesResponse getWbStocksBySizes(String apiKey, Long nmId) {
        return self.getWbStocksBySizes(apiKey, nmId, null);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public WbStocksSizesResponse getWbStocksBySizes(String apiKey, Long nmId, Cabinet cabinet) {
        WbStocksSizesRequest request = buildStocksRequest(nmId);
        WbStocksSizesResponse response = stocksApiClient.getWbStocksBySizes(apiKey, request);

        if (isEmptyResponse(response)) {
            log.warn("Не получено остатков по размерам на складах WB для nmID {}", nmId);
            return createEmptyResponse();
        }

        List<WbStocksSizesResponse.SizeItem> sizeItems = getSizeItemsFromResponse(response);
        log.info("Получено {} размеров/складов с остатками на складах WB для nmID {}", sizeItems.size(), nmId);

        saveWbStocksBySizes(nmId, sizeItems, cabinet);
        return response;
    }

    /**
     * Обновляет остатки по размерам на складах WB для всех указанных артикулов кабинета.
     */
    public void updateStocksForCabinet(Cabinet cabinet, String apiKey, List<Long> nmIds) {
        if (nmIds == null || nmIds.isEmpty()) {
            return;
        }
        log.info("Начало обновления остатков товаров на складах WB для кабинета (ID: {}), товаров: {}", cabinet.getId(), nmIds.size());
        for (Long nmId : nmIds) {
            try {
                self.getWbStocksBySizes(apiKey, nmId, cabinet);
            } catch (ResourceAccessException e) {
                if (e.getCause() instanceof UnknownHostException) {
                    log.error("Ошибка при обновлении остатков для nmID {}: не удалось разрешить хост WB API (DNS). Проверьте доступность {} и настройки DNS на сервере.", nmId, WB_ANALYTICS_HOST);
                } else {
                    log.error("Ошибка при обновлении остатков для артикула {}: {}", nmId, e.getMessage());
                }
            } catch (Exception e) {
                log.error("Ошибка при обновлении остатков для артикула {}: {}", nmId, e.getMessage());
            }
        }
        log.info("Завершено обновление остатков товаров на складах WB для кабинета (ID: {})", cabinet.getId());
    }

    /**
     * Сохраняет остатки товаров по размерам на складах WB в БД.
     * Данные перезаписываются, время записи фиксируется в created_at и updated_at.
     * Склады, которых нет в текущем ответе WB по обработанному баркоду, обнуляются:
     * иначе после смены ID складов в API в сумме FBO остаются старые строки.
     *
     * @param nmId артикул товара
     * @param sizeItems список размеров с остатками
     */
    private void saveWbStocksBySizes(Long nmId, List<WbStocksSizesResponse.SizeItem> sizeItems, Cabinet cabinet) {
        if (cabinet == null) {
            log.warn("Кабинет не указан, остатки не сохранены");
            return;
        }
        SaveStatistics statistics = new SaveStatistics();
        Set<String> processedBarcodes = new HashSet<>();
        Set<StockKey> warehousesFromResponse = new HashSet<>();

        for (WbStocksSizesResponse.SizeItem sizeItem : sizeItems) {
            if (!isValidSizeItem(sizeItem)) {
                statistics.incrementSkipped();
                continue;
            }

            processSizeItem(nmId, sizeItem, statistics, cabinet, processedBarcodes, warehousesFromResponse);
        }

        int zeroedCount = zeroStocksMissingFromResponse(
                nmId,
                cabinet.getId(),
                processedBarcodes,
                warehousesFromResponse
        );
        statistics.addZeroed(zeroedCount);

        logSaveStatistics(statistics);
    }

    /**
     * Обрабатывает один размер товара.
     * Учитывает случаи:
     * - Товар с размерами (chrtID != null) - ищем баркод по chrtID
     * - Товар без размеров (chrtID == null, techSize="0") - берем первый баркод товара
     */
    private void processSizeItem(
            Long nmId,
            WbStocksSizesResponse.SizeItem sizeItem,
            SaveStatistics statistics,
            Cabinet cabinet,
            Set<String> processedBarcodes,
            Set<StockKey> warehousesFromResponse
    ) {
        if (sizeItem.getOffices() == null) {
            statistics.incrementSkipped();
            return;
        }

        String barcode = findBarcodeForSizeItem(nmId, sizeItem, cabinet.getId());
        if (barcode == null || barcode.isEmpty()) {
            log.warn("Не найден баркод для товара nmID {} и размера chrtID {} в кабинете {}, пропускаем", nmId, sizeItem.getChrtID(), cabinet.getId());
            statistics.incrementSkipped();
            return;
        }

        processedBarcodes.add(barcode);
        for (WbStocksSizesResponse.OfficeStock office : sizeItem.getOffices()) {
            if (isValidOffice(office)) {
                warehousesFromResponse.add(new StockKey(office.getOfficeID(), barcode));
                processOfficeStock(nmId, office, barcode, statistics, cabinet);
            }
        }
    }

    /**
     * Обнуляет остатки артикула по складам, которых нет в текущем ответе WB.
     * Затрагиваются только баркоды, успешно сопоставленные с ответом: если размер пропущен
     * из‑за отсутствия баркода, его старые строки не трогаем.
     *
     * @return число обнулённых строк
     */
    private int zeroStocksMissingFromResponse(
            Long nmId,
            Long cabinetId,
            Set<String> processedBarcodes,
            Set<StockKey> warehousesFromResponse
    ) {
        if (processedBarcodes.isEmpty()) {
            return 0;
        }

        List<WbProductStock> existingStocks = stockRepository.findByNmIdAndCabinet_Id(nmId, cabinetId);
        List<WbProductStock> stocksToZero = new ArrayList<>();
        LocalDateTime zeroedAt = LocalDateTime.now();

        for (WbProductStock stock : existingStocks) {
            if (!processedBarcodes.contains(stock.getBarcode())) {
                continue;
            }
            StockKey stockKey = new StockKey(stock.getWarehouseId(), stock.getBarcode());
            if (warehousesFromResponse.contains(stockKey)) {
                continue;
            }
            if (stock.getAmount() == null || stock.getAmount() == 0) {
                continue;
            }
            stock.setAmount(0);
            stock.setUpdatedAt(zeroedAt);
            stocksToZero.add(stock);
        }

        if (!stocksToZero.isEmpty()) {
            stockRepository.saveAll(stocksToZero);
        }
        return stocksToZero.size();
    }

    /**
     * Обрабатывает остатки на одном складе.
     */
    private void processOfficeStock(Long nmId, WbStocksSizesResponse.OfficeStock office,
                                    String barcode, SaveStatistics statistics, Cabinet cabinet) {
        Long stockCount = getStockCount(office);
        Optional<WbProductStock> existingStock = findExistingStock(nmId, office.getOfficeID(), barcode, cabinet.getId());

        try {
            if (existingStock.isPresent()) {
                updateExistingStock(existingStock.get(), stockCount);
                statistics.incrementUpdated();
            } else {
                if (shouldCreateNewStock(stockCount)) {
                    createNewStock(nmId, office.getOfficeID(), barcode, stockCount, cabinet);
                    statistics.incrementSaved();
                } else {
                    statistics.incrementSkipped();
                }
            }
        } catch (Exception e) {
            log.error("Ошибка при сохранении остатка для nmID {}, warehouseId {}, barcode {}, amount {}: {}",
                    nmId, office.getOfficeID(), barcode, stockCount, e.getMessage());
            clearPersistenceContextSafely();
            statistics.incrementSkipped();
        }
    }

    private void clearPersistenceContextSafely() {
        try {
            entityManager.clear();
        } catch (Exception ignore) {
            // не маскируем исходную ошибку
        }
    }

    /**
     * Обновляет существующую запись об остатках.
     */
    private void updateExistingStock(WbProductStock stock, Long stockCount) {
        stock.setAmount(stockCount.intValue());
        stock.setUpdatedAt(LocalDateTime.now());
        stockRepository.save(stock);
    }

    private void createNewStock(Long nmId, Long warehouseId, String barcode, Long stockCount, Cabinet cabinet) {
        ensureWarehouseForStock(warehouseId);
        WbProductStock stock = WbProductStock.builder()
                .nmId(nmId)
                .cabinet(cabinet)
                .warehouseId(warehouseId)
                .barcode(barcode)
                .amount(stockCount.intValue())
                .build();
        stockRepository.save(stock);
    }

    /**
     * FK на {@code wb_warehouses}: если склада ещё нет в справочнике — создаём заглушку.
     */
    private void ensureWarehouseForStock(Long warehouseId) {
        if (warehouseId == null) {
            return;
        }
        if (warehouseId > Integer.MAX_VALUE || warehouseId < Integer.MIN_VALUE) {
            log.warn("warehouseId {} вне диапазона Integer, заглушку не создаём", warehouseId);
            return;
        }
        warehouseService.ensureWarehouseExists(warehouseId.intValue());
    }

    /**
     * Находит баркод для размера товара.
     * Для товаров с размерами (chrtID != null) ищет по chrtID.
     * Для товаров без размеров (chrtID == null) берет первый баркод товара.
     *
     * @param nmId артикул товара
     * @param sizeItem элемент размера из ответа API
     * @return баркод или null, если не найден
     */
    private String findBarcodeForSizeItem(Long nmId, WbStocksSizesResponse.SizeItem sizeItem, Long cabinetId) {
        Long chrtId = sizeItem.getChrtID();
        List<WbProductBarcode> barcodes = cabinetId != null
                ? barcodeRepository.findByNmIdAndCabinet_Id(nmId, cabinetId)
                : barcodeRepository.findByNmId(nmId);

        if (chrtId != null) {
            return barcodes.stream()
                    .filter(b -> chrtId.equals(b.getChrtId()))
                    .map(WbProductBarcode::getBarcode)
                    .findFirst()
                    .orElse(null);
        }
        return barcodes.stream()
                .map(WbProductBarcode::getBarcode)
                .findFirst()
                .orElse(null);
    }

    /**
     * Создает запрос для получения остатков.
     */
    private WbStocksSizesRequest buildStocksRequest(Long nmId) {
        LocalDate yesterday = LocalDate.now().minusDays(1);
        WbStocksSizesRequest.Period period = WbStocksSizesRequest.Period.builder()
                .start(yesterday.toString())
                .end(yesterday.toString())
                .build();

        WbStocksSizesRequest.OrderBy orderBy = WbStocksSizesRequest.OrderBy.builder()
                .field(ORDER_FIELD_STOCK_COUNT)
                .mode(ORDER_MODE_ASC)
                .build();

        return WbStocksSizesRequest.builder()
                .nmID(nmId)
                .currentPeriod(period)
                .stockType(STOCK_TYPE_WB)
                .orderBy(orderBy)
                .includeOffice(true)
                .build();
    }

    /**
     * Возвращает список размеров для сохранения.
     * Если API вернул data.sizes — используем его; если только data.offices — один «синтетический» размер с этими складами.
     */
    private List<WbStocksSizesResponse.SizeItem> getSizeItemsFromResponse(WbStocksSizesResponse response) {
        WbStocksSizesResponse.Data data = response.getData();
        if (data.getSizes() != null && !data.getSizes().isEmpty()) {
            return data.getSizes();
        }
        if (data.getOffices() != null && !data.getOffices().isEmpty()) {
            WbStocksSizesResponse.SizeItem synthetic = WbStocksSizesResponse.SizeItem.builder()
                    .name(null)
                    .chrtID(null)
                    .offices(data.getOffices())
                    .metrics(null)
                    .build();
            return List.of(synthetic);
        }
        return List.of();
    }

    /**
     * Проверяет, является ли ответ пустым.
     * Учитывает оба формата API: data.sizes (по размерам) и data.offices (только по складам).
     */
    private boolean isEmptyResponse(WbStocksSizesResponse response) {
        if (response == null || response.getData() == null) {
            return true;
        }
        WbStocksSizesResponse.Data data = response.getData();
        boolean hasSizes = data.getSizes() != null && !data.getSizes().isEmpty();
        boolean hasOffices = data.getOffices() != null && !data.getOffices().isEmpty();
        return !hasSizes && !hasOffices;
    }

    /**
     * Создает пустой ответ.
     */
    private WbStocksSizesResponse createEmptyResponse() {
        return WbStocksSizesResponse.builder()
                .data(WbStocksSizesResponse.Data.builder()
                        .sizes(List.of())
                        .build())
                .build();
    }

    /**
     * Проверяет валидность размера.
     * Для товаров без размеров name может быть null или пустым,
     * но сам sizeItem должен существовать.
     */
    private boolean isValidSizeItem(WbStocksSizesResponse.SizeItem sizeItem) {
        return sizeItem != null;
    }

    /**
     * Проверяет валидность склада.
     * Учитывает, что склады продавца могут иметь regionName="Маркетплейс" и officeName="",
     * но officeID должен быть заполнен.
     */
    private boolean isValidOffice(WbStocksSizesResponse.OfficeStock office) {
        if (office == null || office.getOfficeID() == null || office.getMetrics() == null) {
            return false;
        }
        
        // Склады продавца приходят с regionName="Маркетплейс" и officeName=""
        // Это валидные данные, их тоже нужно обрабатывать
        return true;
    }

    /**
     * Получает количество остатков на складе.
     */
    private Long getStockCount(WbStocksSizesResponse.OfficeStock office) {
        Long stockCount = office.getMetrics().getStockCount();
        return stockCount != null ? stockCount : DEFAULT_STOCK_COUNT;
    }

    private Optional<WbProductStock> findExistingStock(Long nmId, Long warehouseId, String barcode, Long cabinetId) {
        return stockRepository.findByNmIdAndWarehouseIdAndBarcodeAndCabinetId(nmId, warehouseId, barcode, cabinetId);
    }

    /**
     * Определяет, нужно ли создавать новую запись.
     */
    private boolean shouldCreateNewStock(Long stockCount) {
        return stockCount > 0;
    }

    /**
     * Логирует статистику сохранения.
     */
    private void logSaveStatistics(SaveStatistics statistics) {
        log.info("Сохранено остатков по размерам на складах WB: создано {}, обновлено {}, обнулено {}, пропущено {}",
                statistics.getSaved(), statistics.getUpdated(), statistics.getZeroed(), statistics.getSkipped());
    }

    /**
     * Ключ строки остатка: склад + баркод размера.
     */
    private record StockKey(Long warehouseId, String barcode) {
    }

    /**
     * Класс для подсчёта статистики сохранения.
     */
    @Getter
    private static class SaveStatistics {
        private int saved = 0;
        private int updated = 0;
        private int skipped = 0;
        private int zeroed = 0;

        void incrementSaved() {
            saved++;
        }

        void incrementUpdated() {
            updated++;
        }

        void incrementSkipped() {
            skipped++;
        }

        void addZeroed(int zeroedCount) {
            zeroed += zeroedCount;
        }
    }
}

