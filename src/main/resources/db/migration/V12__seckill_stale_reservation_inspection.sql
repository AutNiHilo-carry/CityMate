ALTER TABLE tb_business_outbox
  ADD INDEX idx_outbox_aggregate_kind_state (aggregate_id,kind,state);
