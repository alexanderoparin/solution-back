-- Причина и автор отключения А/Б-теста (для карточки завершённого теста).

ALTER TABLE solution.wb_ab_test
    ADD COLUMN IF NOT EXISTS stop_reason VARCHAR(32),
    ADD COLUMN IF NOT EXISTS stopped_by_user_id BIGINT,
    ADD COLUMN IF NOT EXISTS stopped_by_display VARCHAR(255);

COMMENT ON COLUMN solution.wb_ab_test.stop_reason IS
    'Причина отключения: MANUAL | MANUAL_CANCEL_START | MANUAL_SET_MAIN | BY_DURATION | TRUST_US | START_FAILED';
COMMENT ON COLUMN solution.wb_ab_test.stopped_by_user_id IS
    'Пользователь, отключивший тест; NULL — автостоп или ошибка старта';
COMMENT ON COLUMN solution.wb_ab_test.stopped_by_display IS
    'Снимок имени/email автора отключения на момент действия';

-- Упавшие на старте: причина известна и без бэкфилла автора.
UPDATE solution.wb_ab_test
SET stop_reason = 'START_FAILED'
WHERE status = 'DISABLED'
  AND failed_at_start = TRUE
  AND stop_reason IS NULL;
