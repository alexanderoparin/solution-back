package ru.oparin.solution.model;

/**
 * Причина отключения / завершения А/Б-теста.
 */
public enum WbAbTestStopReason {
    /** Пользователь выключил работающий тест. */
    MANUAL,
    /** Пользователь отменил запуск до ENABLED. */
    MANUAL_CANCEL_START,
    /** Пользователь завершил тест кнопкой «Завершить с этим фото». */
    MANUAL_SET_MAIN,
    /** Автостоп по истечении длительности. */
    BY_DURATION,
    /** Автостоп по эвристике «доверить Clicki». */
    TRUST_US,
    /** Старт не удался (токен, фото, ошибка WB). */
    START_FAILED
}
