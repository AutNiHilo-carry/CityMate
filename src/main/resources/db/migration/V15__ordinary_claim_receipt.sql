CREATE TABLE tb_ordinary_claim_receipt (
  claim_id BIGINT NOT NULL PRIMARY KEY,
  user_id BIGINT UNSIGNED NOT NULL,
  order_id BIGINT NOT NULL,
  KEY idx_ordinary_claim_order (order_id),
  CONSTRAINT fk_ordinary_claim_order
    FOREIGN KEY (order_id) REFERENCES tb_voucher_order(id) ON DELETE CASCADE
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
