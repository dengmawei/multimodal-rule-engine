-- 保留从未取得执行权的旧候选命令和原归档，供审计与后续候选读取。
ALTER TABLE task_sample_recovery DROP CHECK task_sample_recovery_chk_1,
  ADD CONSTRAINT task_sample_recovery_chk_1 CHECK (state IN ('FENCED','ACTIVE','SUPERSEDED') AND expected_gate_revision>0);
