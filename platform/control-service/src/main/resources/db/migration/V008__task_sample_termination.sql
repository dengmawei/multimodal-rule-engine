-- RUNNING 接收来源，DRAINING 仅允许已有责任继续。正常收尾使用独立阶段和原有资源关闭证明。
ALTER TABLE task_run_gate DROP CHECK task_run_gate_chk_1,
  ADD CONSTRAINT task_run_gate_chk_1 CHECK (mode IN ('PREPARING','RUNNING','DRAINING','CLOSED') AND revision>0);
ALTER TABLE task_run_start DROP CHECK task_run_start_chk_1,
  ADD CONSTRAINT task_run_start_chk_1 CHECK (phase IN
    ('ACCEPTED','PREPARING','PREPARED','ABORTING','ABORTED','STOPPING','STOPPED','COMPLETED'));

CREATE TABLE IF NOT EXISTS task_sample_termination (
  operation_id VARCHAR(128) NOT NULL,
  termination_id VARCHAR(128) NOT NULL,
  reason VARCHAR(12) NOT NULL,
  cutoff INT NOT NULL,
  lane_id VARCHAR(128) NULL,
  edge_sequence BIGINT NULL,
  inbox_epoch BIGINT NULL,
  unit_sequence BIGINT NULL,
  PRIMARY KEY (operation_id),
  UNIQUE KEY uq_task_sample_termination_id (termination_id),
  CHECK (cutoff BETWEEN 0 AND 256),
  CHECK ((reason='STOP' AND lane_id IS NULL AND edge_sequence IS NULL AND inbox_epoch IS NULL AND unit_sequence IS NULL)
    OR (reason='END' AND lane_id IS NOT NULL AND edge_sequence IS NOT NULL AND inbox_epoch IS NOT NULL AND unit_sequence IS NOT NULL
        AND edge_sequence>0 AND inbox_epoch>0 AND unit_sequence>0))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_bin;
