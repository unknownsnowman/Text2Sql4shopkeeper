-- Synthetic orders for testing the second quarter of 2025.
-- Existing records are preserved when this seed is applied again.
USE dw;

START TRANSACTION;

INSERT INTO dim_date (date_id, year, quarter, month, day)
WITH RECURSIVE quarter_dates AS (
    SELECT DATE('2025-04-01') AS order_date
    UNION ALL
    SELECT DATE_ADD(order_date, INTERVAL 1 DAY)
    FROM quarter_dates
    WHERE order_date < '2025-06-30'
)
SELECT CAST(DATE_FORMAT(order_date, '%Y%m%d') AS UNSIGNED),
       YEAR(order_date), 'Q2', MONTH(order_date), DAY(order_date)
FROM quarter_dates
ON DUPLICATE KEY UPDATE date_id = dim_date.date_id;

INSERT INTO fact_order (
    order_id, customer_id, product_id, date_id, region_id, order_quantity, order_amount
)
WITH quarter_days AS (
    SELECT date_id, DATEDIFF(STR_TO_DATE(date_id, '%Y%m%d'), '2025-04-01') AS day_index
    FROM dim_date
    WHERE date_id >= 20250401 AND date_id < 20250701
),
order_items AS (
    SELECT date_id,
           MOD(day_index, 20) + 1 AS customer_number,
           MOD(day_index * 7, 15) + 1 AS product_number,
           MOD(day_index, 6) + 1 AS region_number,
           MOD(FLOOR(day_index / 6), 3) + 1 AS quantity
    FROM quarter_days
)
SELECT CONCAT('SEEDQ2', order_items.date_id),
       CONCAT('C', LPAD(customer_number, 3, '0')),
       CONCAT('P', LPAD(product_number, 3, '0')),
       order_items.date_id,
       CONCAT('R', LPAD(region_number, 3, '0')),
       quantity,
       quantity * ELT(
           product_number, 8999.00, 9499.00, 6999.00, 5499.00, 3200.00,
           899.00, 1299.00, 149.00, 599.00, 25.00, 5.00, 5.00, 3.50, 1399.00, 899.00
       )
FROM order_items
ON DUPLICATE KEY UPDATE order_id = fact_order.order_id;

COMMIT;
