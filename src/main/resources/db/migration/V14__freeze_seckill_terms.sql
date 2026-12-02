ALTER TABLE tb_seckill_activity
  ADD COLUMN shop_id_snapshot BIGINT NULL,
  ADD COLUMN pay_value_snapshot BIGINT NULL,
  ADD COLUMN actual_value_snapshot BIGINT NULL,
  ADD COLUMN title_snapshot VARCHAR(255) NULL,
  ADD COLUMN rules_snapshot VARCHAR(1024) NULL;

-- Existing live activities adopt the terms available at upgrade time.
UPDATE tb_seckill_activity a JOIN tb_voucher v ON v.id=a.voucher_id
SET a.shop_id_snapshot=v.shop_id, a.pay_value_snapshot=v.pay_value,
    a.actual_value_snapshot=v.actual_value, a.title_snapshot=v.title, a.rules_snapshot=v.rules
WHERE a.has_published=1;

ALTER TABLE tb_voucher_order
  ADD COLUMN actual_value_snapshot BIGINT NULL,
  MODIFY COLUMN title_snapshot VARCHAR(255) NULL,
  MODIFY COLUMN rules_snapshot VARCHAR(1024) NULL;
