-- 回退期间保持停写，复核目录一致后原子恢复，不能重复运行建表脚本。
RENAME TABLE archived_asset_resource_version TO asset_resource_version,
             archived_asset_calendar_segment TO asset_calendar_segment,
             archived_asset_calendar_default TO asset_calendar_default,
             archived_asset_resource_hold TO asset_resource_hold;
