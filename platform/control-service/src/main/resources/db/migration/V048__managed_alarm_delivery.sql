-- 每个获准的持续告警原分区只有一个头。物理明细从 1 递增，排除行保留原位置，不占正式交付序号。
CREATE TABLE managed_alarm_delivery (
  partition_digest CHAR(71) NOT NULL,
  entry_no BIGINT NOT NULL,
  frame_digest CHAR(71),
  frame_ordinal INT,
  entry_state VARCHAR(16) NOT NULL,
  revision_no BIGINT NOT NULL,
  delivery_seq BIGINT,
  business_digest CHAR(71),
  envelope_digest CHAR(71),
  entry_body MEDIUMTEXT NOT NULL,
  PRIMARY KEY (partition_digest, entry_no),
  UNIQUE KEY uk_alarm_delivery_frame (partition_digest, frame_digest, frame_ordinal),
  UNIQUE KEY uk_alarm_delivery_sequence (partition_digest, delivery_seq),
  UNIQUE KEY uk_alarm_delivery_business (partition_digest, business_digest),
  UNIQUE KEY uk_alarm_delivery_envelope (partition_digest, envelope_digest),
  -- 头和候选不取得正式唯一键。仅原计算提交后才同时分配顺序、业务事件和信封。
  CONSTRAINT chk_alarm_delivery_slot CHECK (
    revision_no > 0 AND (
      (entry_no = 0 AND entry_state = 'HEAD' AND frame_digest IS NULL AND frame_ordinal IS NULL)
      OR (entry_no > 0 AND entry_state IN ('CANDIDATE', 'EXCLUDED', 'COMMITTED')
          AND frame_digest IS NOT NULL AND frame_ordinal IS NOT NULL AND frame_ordinal >= 0)
    )
  ),
  CONSTRAINT chk_alarm_delivery_order CHECK (
    (entry_state = 'COMMITTED' AND delivery_seq IS NOT NULL AND delivery_seq > 0
        AND business_digest IS NOT NULL AND envelope_digest IS NOT NULL)
    OR (entry_state <> 'COMMITTED' AND delivery_seq IS NULL
        AND business_digest IS NULL AND envelope_digest IS NULL)
  )
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_bin;
