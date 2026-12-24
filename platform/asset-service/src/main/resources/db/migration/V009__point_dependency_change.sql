-- 原预留与决定原文不变。已有行两个字段均为空，继续按原请求查证。
ALTER TABLE asset_point_production
  ADD COLUMN previous_request_id VARCHAR(128) NULL,
  ADD COLUMN frozen_plan_digest CHAR(71) NULL;
