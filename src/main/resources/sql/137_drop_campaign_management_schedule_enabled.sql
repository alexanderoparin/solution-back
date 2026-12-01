-- Удаление неиспользуемого флага schedule_enabled.
-- Тумблер расписания в UI/биддере — только manual_stopped (true = расписание выкл).

ALTER TABLE solution.wb_campaign_management_state
    DROP COLUMN IF EXISTS schedule_enabled;
