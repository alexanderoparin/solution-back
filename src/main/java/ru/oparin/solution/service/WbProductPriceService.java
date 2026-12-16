package ru.oparin.solution.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.oparin.solution.dto.wb.WbProductPricesResponse;
import ru.oparin.solution.model.Cabinet;
import ru.oparin.solution.model.WbProductPriceHistory;
import ru.oparin.solution.repository.WbProductPriceHistoryRepository;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.*;

/**
 * Сервис для работы с ценами товаров.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WbProductPriceService {

    private final WbProductPriceHistoryRepository priceHistoryRepository;

    /**
     * Сохраняет цены товаров за дату для кабинета.
     */
    @Transactional
    public void savePrices(WbProductPricesResponse response, LocalDate yesterdayDate, Cabinet cabinet) {
        if (response == null || response.getData() == null || response.getData().getListGoods() == null) {
            log.warn("Получен пустой ответ с ценами товаров");
            return;
        }

        List<WbProductPriceHistory> built = new ArrayList<>();
        int skippedCount = 0;

        for (WbProductPricesResponse.Good good : response.getData().getListGoods()) {
            if (!isValidGood(good)) {
                log.warn("Пропущен некорректный товар: nmId={}", good.getNmId());
                skippedCount++;
                continue;
            }

            built.addAll(processGood(good, yesterdayDate, cabinet));
        }

        if (built.isEmpty()) {
            log.warn("Нет данных для сохранения цен");
            return;
        }

        Map<NmSizeKey, WbProductPriceHistory> incomingByKey = dedupeByNmAndSize(built);
        List<Long> nmIds = incomingByKey.keySet().stream().map(NmSizeKey::nmId).distinct().toList();
        Map<NmSizeKey, WbProductPriceHistory> existingByKey = loadExistingPriceMap(nmIds, yesterdayDate, cabinet.getId());

        List<WbProductPriceHistory> toPersist = new ArrayList<>();
        for (WbProductPriceHistory incoming : incomingByKey.values()) {
            NmSizeKey key = NmSizeKey.of(incoming);
            WbProductPriceHistory row = existingByKey.get(key);
            if (row != null) {
                applyPriceFieldsFromApi(row, incoming);
                toPersist.add(row);
            } else {
                toPersist.add(incoming);
            }
        }

        priceHistoryRepository.saveAll(toPersist);
        alignSppDiscountAcrossSizeRows(nmIds, yesterdayDate, cabinet.getId());
        log.info("Сохранено записей цен: {} (уникальных ключей nm+size: {}, пропущено товаров: {})",
                toPersist.size(), incomingByKey.size(), skippedCount);
    }

    /**
     * Копирует известное СПП на все строки цены за день по одному nmId.
     * Нужно, когда после синхронизации из заказов появилась строка по размеру с СПП,
     * а следующая загрузка цен добавила агрегат без размера с {@code sppDiscount = null} —
     * иначе в аналитике выбиралась бы строка без СПП.
     */
    private void alignSppDiscountAcrossSizeRows(List<Long> nmIds, LocalDate date, Long cabinetId) {
        if (cabinetId == null || nmIds == null || nmIds.isEmpty()) {
            return;
        }
        for (Long nmId : new LinkedHashSet<>(nmIds)) {
            List<WbProductPriceHistory> rows = priceHistoryRepository.findByNmIdAndDateAndCabinet_Id(nmId, date, cabinetId);
            if (rows.size() < 2) {
                continue;
            }
            BigDecimal spp = rows.stream()
                    .map(WbProductPriceHistory::getSppDiscount)
                    .filter(Objects::nonNull)
                    .findFirst()
                    .orElse(null);
            if (spp == null) {
                continue;
            }
            boolean changed = false;
            for (WbProductPriceHistory row : rows) {
                if (row.getSppDiscount() == null) {
                    row.setSppDiscount(spp);
                    changed = true;
                }
            }
            if (changed) {
                priceHistoryRepository.saveAll(rows);
            }
        }
    }

    private static Map<NmSizeKey, WbProductPriceHistory> dedupeByNmAndSize(List<WbProductPriceHistory> rows) {
        Map<NmSizeKey, WbProductPriceHistory> map = new LinkedHashMap<>();
        for (WbProductPriceHistory row : rows) {
            map.put(NmSizeKey.of(row), row);
        }
        return map;
    }

    private Map<NmSizeKey, WbProductPriceHistory> loadExistingPriceMap(List<Long> nmIds, LocalDate date, Long cabinetId) {
        List<WbProductPriceHistory> existing = priceHistoryRepository.findByNmIdInAndDateAndCabinet_Id(nmIds, date, cabinetId);
        Map<NmSizeKey, WbProductPriceHistory> map = new HashMap<>();
        for (WbProductPriceHistory row : existing) {
            map.put(NmSizeKey.of(row), row);
        }
        return map;
    }

    /**
     * Обновляет поля снимка цены из WB; sppDiscount не трогаем (его заполняет синхронизация заказов).
     */
    private static void applyPriceFieldsFromApi(WbProductPriceHistory target, WbProductPriceHistory source) {
        target.setTechSizeName(source.getTechSizeName());
        target.setPrice(source.getPrice());
        target.setDiscountedPrice(source.getDiscountedPrice());
        target.setClubDiscountedPrice(source.getClubDiscountedPrice());
        target.setDiscount(source.getDiscount());
        target.setClubDiscount(source.getClubDiscount());
        target.setEditableSizePrice(source.getEditableSizePrice());
    }

    private record NmSizeKey(Long nmId, Long sizeId) {
        static NmSizeKey of(WbProductPriceHistory p) {
            return new NmSizeKey(p.getNmId(), p.getSizeId());
        }
    }

    private boolean isValidGood(WbProductPricesResponse.Good good) {
        return good != null
                && good.getNmId() != null
                && good.getDiscount() != null
                && good.getClubDiscount() != null
                && good.getSizes() != null
                && !good.getSizes().isEmpty();
    }

    private List<WbProductPriceHistory> processGood(WbProductPricesResponse.Good good, LocalDate date, Cabinet cabinet) {
        List<WbProductPriceHistory> prices = new ArrayList<>();

        if (areAllPricesEqual(good.getSizes())) {
            WbProductPriceHistory price = createPriceHistory(good, date, null, null, good.getSizes().get(0), cabinet);
            prices.add(price);
        } else {
            for (WbProductPricesResponse.Size size : good.getSizes()) {
                if (isValidSize(size)) {
                    WbProductPriceHistory price = createPriceHistory(good, date, size.getSizeId(), size.getTechSizeName(), size, cabinet);
                    prices.add(price);
                }
            }
        }

        return prices;
    }

    private boolean areAllPricesEqual(List<WbProductPricesResponse.Size> sizes) {
        if (sizes == null || sizes.isEmpty() || sizes.size() == 1) {
            return true;
        }

        WbProductPricesResponse.Size firstSize = sizes.get(0);
        if (!isValidSize(firstSize)) {
            return false;
        }

        BigDecimal firstPrice = firstSize.getPrice();
        BigDecimal firstDiscountedPrice = firstSize.getDiscountedPrice();
        BigDecimal firstClubDiscountedPrice = firstSize.getClubDiscountedPrice();

        return sizes.stream().allMatch(size -> {
            if (!isValidSize(size)) {
                return false;
            }
            return compareBigDecimals(firstPrice, size.getPrice())
                    && compareBigDecimals(firstDiscountedPrice, size.getDiscountedPrice())
                    && compareBigDecimals(firstClubDiscountedPrice, size.getClubDiscountedPrice());
        });
    }

    private boolean compareBigDecimals(BigDecimal first, BigDecimal second) {
        if (first == null && second == null) {
            return true;
        }
        if (first == null || second == null) {
            return false;
        }
        return first.compareTo(second) == 0;
    }

    private boolean isValidSize(WbProductPricesResponse.Size size) {
        return size != null
                && size.getPrice() != null
                && size.getDiscountedPrice() != null
                && size.getClubDiscountedPrice() != null;
    }

    private WbProductPriceHistory createPriceHistory(
            WbProductPricesResponse.Good good,
            LocalDate date,
            Long sizeId,
            String techSizeName,
            WbProductPricesResponse.Size size,
            Cabinet cabinet
    ) {
        return WbProductPriceHistory.builder()
                .nmId(good.getNmId())
                .cabinet(cabinet)
                .date(date)
                .sizeId(sizeId)
                .techSizeName(techSizeName)
                .price(size.getPrice())
                .discountedPrice(size.getDiscountedPrice())
                .clubDiscountedPrice(size.getClubDiscountedPrice())
                .discount(good.getDiscount())
                .clubDiscount(good.getClubDiscount())
                .sppDiscount(null)
                .editableSizePrice(good.getEditableSizePrice())
                .build();
    }

    /**
     * Получает текущую цену товара (за вчерашнюю дату).
     */
    public List<WbProductPriceHistory> getCurrentPrices(Long nmId, LocalDate yesterdayDate) {
        return priceHistoryRepository.findByNmIdAndDate(nmId, yesterdayDate);
    }

    /**
     * Получает цены для списка товаров за указанную дату по кабинету.
     */
    public List<WbProductPriceHistory> getPricesByNmIdsAndDate(List<Long> nmIds, LocalDate date, Long cabinetId) {
        return priceHistoryRepository.findByNmIdInAndDateAndCabinet_Id(nmIds, date, cabinetId);
    }

    /**
     * Получает цены для списка товаров за дату (без фильтра по кабинету, для обратной совместимости).
     */
    public List<WbProductPriceHistory> getPricesByNmIdsAndDate(List<Long> nmIds, LocalDate date) {
        return priceHistoryRepository.findByNmIdInAndDate(nmIds, date);
    }

    /**
     * Обновляет поле sppDiscount для записей цен за указанную дату.
     * Значение — средний СПП (%) по заказам за день (см. {@code WbProductPricesSyncService}).
     *
     * @param sppByNmId Map: nmId → средний СПП в процентах (до сотых)
     * @param date дата снимка цен
     */
    @Transactional
    public void updateSppDiscount(java.util.Map<Long, BigDecimal> sppByNmId, LocalDate date) {
        updateSppDiscount(sppByNmId, date, null);
    }

    @Transactional
    public void updateSppDiscount(java.util.Map<Long, BigDecimal> sppByNmId, LocalDate date, Long cabinetId) {
        if (sppByNmId == null || sppByNmId.isEmpty()) {
            log.warn("Нет данных СПП для обновления за дату {}", date);
            return;
        }

        int updatedCount = 0;
        for (java.util.Map.Entry<Long, BigDecimal> entry : sppByNmId.entrySet()) {
            Long nmId = entry.getKey();
            BigDecimal sppDiscount = entry.getValue();

            if (nmId == null || sppDiscount == null) {
                continue;
            }

            List<WbProductPriceHistory> prices = cabinetId != null
                    ? priceHistoryRepository.findByNmIdAndDateAndCabinet_Id(nmId, date, cabinetId)
                    : priceHistoryRepository.findByNmIdAndDate(nmId, date);
            for (WbProductPriceHistory price : prices) {
                price.setSppDiscount(sppDiscount);
                updatedCount++;
            }
        }

        if (updatedCount > 0) {
            priceHistoryRepository.flush();
            log.info("Обновлено записей цен с СПП за дату {}: {}", date, updatedCount);
        } else {
            log.warn("Не найдено записей цен для обновления СПП за дату {}", date);
        }
    }
}

