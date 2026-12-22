package ru.oparin.solution.util;

import java.util.Locale;

/**
 * Человекочитаемый размер файла: байты, КБ, МБ, ГБ.
 */
public final class ByteSizeFormat {

    private static final String[] UNITS = {"Б", "КБ", "МБ", "ГБ", "ТБ"};

    private ByteSizeFormat() {
    }

    /**
     * Форматирует размер в байтах. Для значений от 1 КБ — один знак после запятой.
     *
     * @param bytes размер в байтах
     * @return строка вида {@code 512 Б}, {@code 12.4 КБ}, {@code 1.7 МБ}
     */
    public static String format(long bytes) {
        if (bytes < 1024) {
            return bytes + " " + UNITS[0];
        }
        double value = bytes;
        int unitIndex = 0;
        while (value >= 1024 && unitIndex < UNITS.length - 1) {
            value /= 1024;
            unitIndex++;
        }
        return String.format(Locale.ROOT, "%.1f %s", value, UNITS[unitIndex]);
    }
}
