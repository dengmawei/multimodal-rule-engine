-- 普通启动保留 NULL。续跑记录直接绑定独立恢复引用，原 RUN 履历和验证代次保持可查询。
SET @package_run_recovery_upgrade = IF(EXISTS(
  SELECT 1 FROM information_schema.columns
  WHERE table_schema=DATABASE() AND table_name='package_run_reference' AND column_name='recovery_reference_id'
), 'SELECT 1', 'ALTER TABLE package_run_reference ADD COLUMN recovery_reference_id VARCHAR(128) NULL AFTER state');
PREPARE package_run_recovery_upgrade FROM @package_run_recovery_upgrade;
EXECUTE package_run_recovery_upgrade;
DEALLOCATE PREPARE package_run_recovery_upgrade;
