-- Пауза РК вне активного слота расписания (по умолчанию как раньше — включена).
-- false: биддер запускает в слоте и следит за бюджетом/лимитом, но вне слота не ставит на паузу.

ALTER TABLE solution.wb_campaign_management_state
    ADD COLUMN IF NOT EXISTS pause_outside_slot BOOLEAN NOT NULL DEFAULT TRUE;

COMMENT ON COLUMN solution.wb_campaign_management_state.pause_outside_slot IS
    'true — вне активного слота биддер ставит РК на паузу; false — вне слота не стопает (ручной запуск из WB сохраняется)';
