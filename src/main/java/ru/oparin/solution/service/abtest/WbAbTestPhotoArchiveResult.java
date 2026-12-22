package ru.oparin.solution.service.abtest;

/**
 * Итог архивации фото завершённых А/Б-тестов: превью оставлено, оригинал удалён.
 *
 * @param testsProcessed   сколько тестов просмотрено
 * @param originalsDeleted сколько оригиналов удалено
 * @param skipped          сколько вариантов пропущено (нет файла, ошибка сжатия, опасный путь)
 * @param freedBytes       суммарный размер удалённых оригиналов
 */
public record WbAbTestPhotoArchiveResult(
        int testsProcessed,
        int originalsDeleted,
        int skipped,
        long freedBytes
) {
    public static WbAbTestPhotoArchiveResult empty() {
        return new WbAbTestPhotoArchiveResult(0, 0, 0, 0L);
    }
}
