ALTER TABLE tb_media_owner
  ADD KEY idx_media_user_state(user_id,state),
  ADD KEY idx_media_state_created(state,created_at);
