-- =====================================================================
-- Распределение по количеству вместо долей:
-- у позиции — количество из чека, у гостя на позиции — потреблённое количество.
-- Старые данные сохраняют смысл: сумма долей была 1.00, количество старых
-- позиций = 1, поэтому s = v * S / P даёт прежние суммы.
-- Расхождение Σv и количества чека более чем на 10% — предупреждение
-- в интерфейсе, а не ошибка БД (агрегатный CHECK в PostgreSQL не выразить).
-- =====================================================================

ALTER TABLE items
    ADD COLUMN quantity NUMERIC(10, 2) NOT NULL DEFAULT 1
        CONSTRAINT chk_items_quantity CHECK (quantity > 0);

ALTER TABLE item_assignments
    RENAME COLUMN share_ratio TO quantity;

ALTER TABLE item_assignments
    DROP CONSTRAINT chk_assignments_share;

ALTER TABLE item_assignments
    ALTER COLUMN quantity TYPE NUMERIC(10, 2);

ALTER TABLE item_assignments
    ADD CONSTRAINT chk_assignments_quantity CHECK (quantity >= 0);
