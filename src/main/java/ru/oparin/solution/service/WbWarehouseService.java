package ru.oparin.solution.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import ru.oparin.solution.dto.wb.WbWarehouseResponse;
import ru.oparin.solution.model.WbWarehouse;
import ru.oparin.solution.repository.WbWarehouseRepository;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Сервис для работы со складами WB.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class WbWarehouseService {

    private static final String UNKNOWN_WAREHOUSE_NAME_PREFIX = "Неизвестный склад ";
    private static final String UNKNOWN_WAREHOUSE_ADDRESS = "Некий адрес";

    private final WbWarehouseRepository warehouseRepository;

    /**
     * Гарантирует запись в справочнике для {@code warehouseId} из остатков WB.
     * Если склада нет — создаёт заглушку «Неизвестный склад N» (N — следующий свободный номер).
     * Позже синк {@link #saveOrUpdateWarehouses} обновит name/address, если WB пришлёт этот id.
     *
     * @param warehouseId id склада (officeId из stocks API)
     */
    @Transactional
    public synchronized void ensureWarehouseExists(Integer warehouseId) {
        if (warehouseId == null) {
            return;
        }
        if (warehouseRepository.existsById(warehouseId)) {
            return;
        }
        int nextNumber = warehouseRepository.findMaxUnknownWarehouseNumber() + 1;
        WbWarehouse placeholder = WbWarehouse.builder()
                .id(warehouseId)
                .name(UNKNOWN_WAREHOUSE_NAME_PREFIX + nextNumber)
                .address(UNKNOWN_WAREHOUSE_ADDRESS)
                .onFire(false)
                .build();
        try {
            warehouseRepository.saveAndFlush(placeholder);
            log.info(
                    "Создан склад-заглушка: id={}, name={} (ожидаем имя из синхронизации складов WB)",
                    warehouseId,
                    placeholder.getName()
            );
        } catch (DataIntegrityViolationException e) {
            if (warehouseRepository.existsById(warehouseId)) {
                log.debug("Склад id={} уже создан параллельно", warehouseId);
                return;
            }
            throw e;
        }
    }

    /**
     * Сохраняет или обновляет список складов WB.
     * Если склад с таким ID уже существует - обновляет его.
     * Если склад новый - создает запись.
     *
     * @param warehouses список складов из API
     */
    @Transactional
    public void saveOrUpdateWarehouses(List<WbWarehouseResponse> warehouses) {
        if (warehouses == null || warehouses.isEmpty()) {
            log.warn("Получен пустой список складов WB");
            new ProcessingResult(0, 0);
            return;
        }

        // Получаем существующие склады из БД
        Set<Integer> existingIds = warehouseRepository.findAll().stream()
                .map(WbWarehouse::getId)
                .collect(Collectors.toSet());

        int createdCount = 0;
        int updatedCount = 0;

        for (WbWarehouseResponse warehouseDto : warehouses) {
            if (!isValidWarehouse(warehouseDto)) {
                log.warn("Пропущен некорректный склад: id={}", warehouseDto.getId());
                continue;
            }

            if (existingIds.contains(warehouseDto.getId())) {
                // Обновляем существующий склад
                updateWarehouse(warehouseDto);
                updatedCount++;
            } else {
                // Создаем новый склад
                createWarehouse(warehouseDto);
                createdCount++;
            }
        }

        log.info("Обработано складов WB: создано {}, обновлено {}", createdCount, updatedCount);
        new ProcessingResult(createdCount, updatedCount);
    }

    private boolean isValidWarehouse(WbWarehouseResponse warehouse) {
        return warehouse != null
                && warehouse.getId() != null
                && warehouse.getName() != null;
    }

    private void createWarehouse(WbWarehouseResponse warehouseDto) {
        WbWarehouse warehouse = mapToWarehouse(warehouseDto);
        warehouseRepository.save(warehouse);
    }

    private void updateWarehouse(WbWarehouseResponse warehouseDto) {
        WbWarehouse existingWarehouse = warehouseRepository.findById(warehouseDto.getId())
                .orElseThrow(() -> new IllegalStateException(
                        "Склад с ID " + warehouseDto.getId() + " не найден в БД"));

        updateWarehouseFields(existingWarehouse, warehouseDto);
        warehouseRepository.save(existingWarehouse);
    }

    private WbWarehouse mapToWarehouse(WbWarehouseResponse dto) {
        return WbWarehouse.builder()
                .id(dto.getId())
                .name(dto.getName())
                .address(dto.getAddress())
                .onFire(false)
                .build();
    }

    /**
     * Обновляет только поля из API WB.
     * Флаг {@code onFire} не трогаем — его выставляют вручную в БД.
     */
    private void updateWarehouseFields(WbWarehouse warehouse, WbWarehouseResponse dto) {
        warehouse.setName(dto.getName());
        warehouse.setAddress(dto.getAddress());
    }

    /**
     * Получает все склады WB из БД.
     */
    public List<WbWarehouse> getAllWarehouses() {
        return warehouseRepository.findAllByOrderByIdAsc();
    }

    private record ProcessingResult(int createdCount, int updatedCount) {
    }
}

