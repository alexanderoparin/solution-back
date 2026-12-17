package ru.oparin.solution.service.retention;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.nio.file.FileStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Еженедельный {@code VACUUM (FULL, ANALYZE)} по таблицам из {@link RetentionCleanupTask}.
 * Запускается отдельно от DELETE (после retention), чтобы вернуть место ОС.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class RetentionVacuumService {

    private static final String SCHEMA = "solution";
    /** Имя таблицы: только snake_case / латиница, без SQL-инъекций. */
    private static final Pattern SAFE_TABLE_NAME = Pattern.compile("^[a-z][a-z0-9_]{1,62}$");
    /** Запас свободного места поверх размера таблицы перед FULL. */
    private static final long FREE_SPACE_MARGIN_BYTES = 512L * 1024L * 1024L;
    /** Таймаут одного VACUUM FULL (сек). */
    private static final int VACUUM_QUERY_TIMEOUT_SEC = 3 * 60 * 60;

    private final List<RetentionCleanupTask> retentionTasks;
    private final DataSource dataSource;

    /**
     * Vacuum всех таблиц retention, от меньшей к большей (меньше риск нехватки места).
     *
     * @return результаты по таблицам
     */
    public List<RetentionVacuumResult> vacuumAllRetentionTables() {
        List<String> tables = collectRetentionTableNames();
        if (tables.isEmpty()) {
            log.warn("Retention vacuum: нет таблиц из RetentionCleanupTask");
            return List.of();
        }

        log.info("Retention vacuum: старт, tables={}", tables);
        long startedAtMs = System.currentTimeMillis();
        List<TableSize> sized = loadSizesAscending(tables);
        List<RetentionVacuumResult> results = new ArrayList<>(sized.size());

        for (TableSize tableSize : sized) {
            results.add(vacuumOne(tableSize.tableName(), tableSize.sizeBytes()));
        }

        long freed = results.stream()
                .filter(r -> !r.skipped())
                .mapToLong(r -> Math.max(0L, r.sizeBeforeBytes() - r.sizeAfterBytes()))
                .sum();
        log.info(
                "Retention vacuum: завершено, tables={}, freedApproxBytes={}, durationMs={}",
                results.size(),
                freed,
                System.currentTimeMillis() - startedAtMs
        );
        return results;
    }

    private RetentionVacuumResult vacuumOne(String tableName, long sizeBeforeBytes) {
        long usable = usableSpaceBytes();
        long required = sizeBeforeBytes + FREE_SPACE_MARGIN_BYTES;
        if (usable >= 0 && usable < required) {
            String reason = String.format(
                    Locale.ROOT,
                    "мало места: usable=%d, need>=%d (table=%d + margin)",
                    usable,
                    required,
                    sizeBeforeBytes
            );
            log.warn("Retention vacuum: пропуск table={}, {}", tableName, reason);
            return new RetentionVacuumResult(tableName, sizeBeforeBytes, sizeBeforeBytes, 0L, true, reason);
        }

        String qualified = SCHEMA + "." + tableName;
        log.info(
                "Retention vacuum: начало table={}, sizeBefore={}, usableApprox={}",
                tableName,
                formatBytes(sizeBeforeBytes),
                usable >= 0 ? formatBytes(usable) : "n/a"
        );
        long startedAtMs = System.currentTimeMillis();
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(true);
            try (Statement statement = connection.createStatement()) {
                statement.setQueryTimeout(VACUUM_QUERY_TIMEOUT_SEC);
                statement.execute("VACUUM (FULL, ANALYZE) " + qualified);
            }
        } catch (Exception e) {
            log.error("Retention vacuum: ошибка table={}: {}", tableName, e.getMessage(), e);
            return new RetentionVacuumResult(
                    tableName,
                    sizeBeforeBytes,
                    sizeBeforeBytes,
                    System.currentTimeMillis() - startedAtMs,
                    true,
                    e.getMessage()
            );
        }

        long sizeAfterBytes = readRelationSizeBytes(tableName);
        long durationMs = System.currentTimeMillis() - startedAtMs;
        log.info(
                "Retention vacuum: готово table={}, sizeBefore={}, sizeAfter={}, freedApprox={}, durationMs={}",
                tableName,
                formatBytes(sizeBeforeBytes),
                formatBytes(sizeAfterBytes),
                formatBytes(Math.max(0L, sizeBeforeBytes - sizeAfterBytes)),
                durationMs
        );
        return new RetentionVacuumResult(tableName, sizeBeforeBytes, sizeAfterBytes, durationMs, false, null);
    }

    private List<String> collectRetentionTableNames() {
        Set<String> names = new LinkedHashSet<>();
        if (retentionTasks == null) {
            return List.of();
        }
        for (RetentionCleanupTask task : retentionTasks) {
            String tableName = task.tableName();
            if (tableName == null || tableName.isBlank()) {
                continue;
            }
            String normalized = tableName.trim().toLowerCase(Locale.ROOT);
            if (!SAFE_TABLE_NAME.matcher(normalized).matches()) {
                log.warn("Retention vacuum: пропуск небезопасного имени таблицы: {}", tableName);
                continue;
            }
            names.add(normalized);
        }
        return List.copyOf(names);
    }

    private List<TableSize> loadSizesAscending(List<String> tables) {
        List<TableSize> sizes = new ArrayList<>(tables.size());
        for (String table : tables) {
            sizes.add(new TableSize(table, readRelationSizeBytes(table)));
        }
        sizes.sort(Comparator.comparingLong(TableSize::sizeBytes));
        return sizes;
    }

    private long readRelationSizeBytes(String tableName) {
        // tableName уже проверен SAFE_TABLE_NAME — безопасная склейка для regclass.
        String sql = "SELECT pg_total_relation_size(?::regclass)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(sql)) {
            ps.setString(1, SCHEMA + "." + tableName);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return rs.getLong(1);
                }
            }
        } catch (Exception e) {
            log.warn("Retention vacuum: не удалось получить размер table={}: {}", tableName, e.getMessage());
        }
        return 0L;
    }

    /**
     * Свободное место на корневом FS приложения (тот же диск, что и данные PG на текущем хосте).
     *
     * @return байты или {@code -1}, если не удалось определить
     */
    private long usableSpaceBytes() {
        try {
            FileStore store = Files.getFileStore(Path.of("/"));
            return store.getUsableSpace();
        } catch (Exception e) {
            log.warn("Retention vacuum: не удалось оценить свободное место: {}", e.getMessage());
            return -1L;
        }
    }

    private static String formatBytes(long bytes) {
        if (bytes < 1024) {
            return bytes + "B";
        }
        double value = bytes;
        String[] units = {"B", "KB", "MB", "GB", "TB"};
        int idx = 0;
        while (value >= 1024 && idx < units.length - 1) {
            value /= 1024;
            idx++;
        }
        return String.format(Locale.ROOT, "%.1f%s", value, units[idx]);
    }

    private record TableSize(String tableName, long sizeBytes) {
    }
}
