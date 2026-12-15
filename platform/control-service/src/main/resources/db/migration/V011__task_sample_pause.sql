-- 分别保存暂停时已接管的输入位置和已经开始计算的轮次位置。
CREATE TABLE IF NOT EXISTS task_sample_pause (
  operation_id VARCHAR(128) NOT NULL,
  pause_id VARCHAR(128) NOT NULL,
  expected_gate_revision BIGINT NOT NULL,
  accepted_position INT NOT NULL,
  issued_position INT NOT NULL,
  confirmed_position INT NOT NULL,
  confirmed_prefix VARCHAR(71) NULL,
  phase VARCHAR(16) NOT NULL,
  active_slot INT GENERATED ALWAYS AS (CASE WHEN phase IN ('PAUSING','PAUSED') THEN 1 ELSE NULL END) VIRTUAL,
  PRIMARY KEY (operation_id,pause_id),
  UNIQUE KEY uq_task_sample_pause_revision (operation_id,expected_gate_revision),
  UNIQUE KEY uq_task_sample_pause_active (operation_id,active_slot),
  CHECK (phase IN ('PAUSING','PAUSED','RESUMED','SUPERSEDED') AND expected_gate_revision>0),
  CHECK (accepted_position BETWEEN issued_position AND 256 AND issued_position>=confirmed_position AND confirmed_position>=0),
  CHECK (phase NOT IN ('PAUSED','RESUMED') OR (confirmed_position=issued_position AND confirmed_prefix IS NOT NULL))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;

ALTER TABLE task_run_gate DROP CHECK task_run_gate_chk_1,
  ADD CONSTRAINT task_run_gate_chk_1 CHECK (mode IN
    ('PREPARING','RUNNING','RECOVERING','PAUSING','PAUSED','DRAINING','CLOSED') AND revision>0);
