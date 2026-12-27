-- 停写并备份后执行。存在持有者时只返回拒绝原因，不移动任何表。
SET @archive_metering = IF(
    EXISTS (SELECT 1 FROM asset_resource_hold WHERE released = FALSE),
    'SELECT ''ACTIVE_RESOURCE_HOLDS'' AS rollback_blocked',
    'RENAME TABLE asset_resource_hold TO archived_asset_resource_hold,
                  asset_calendar_default TO archived_asset_calendar_default,
                  asset_calendar_segment TO archived_asset_calendar_segment,
                  asset_resource_version TO archived_asset_resource_version');
PREPARE archive_metering FROM @archive_metering;
EXECUTE archive_metering;
DEALLOCATE PREPARE archive_metering;
