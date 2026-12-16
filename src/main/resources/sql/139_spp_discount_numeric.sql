-- Средний СПП за день храним с точностью до сотых процента (раньше INTEGER).

ALTER TABLE solution.wb_product_price_history
    ALTER COLUMN spp_discount TYPE NUMERIC(10, 2)
    USING spp_discount::numeric(10, 2);

COMMENT ON COLUMN solution.wb_product_price_history.spp_discount IS
    'Средний СПП (скидка WB) в процентах за день по заказам, округление до сотых.';
