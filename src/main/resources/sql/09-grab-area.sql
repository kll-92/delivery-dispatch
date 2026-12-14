-- Narrow the scan before checking the spherical distance and account binding.
SET @has_area_index := (
    SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='rider'
    AND INDEX_NAME='idx_rider_status_lat_lng'
);
SET @add_area_index := IF(@has_area_index=0,
    'CREATE INDEX idx_rider_status_lat_lng ON rider(status, latitude, longitude)',
    'SELECT 1');
PREPARE area_stmt FROM @add_area_index;
EXECUTE area_stmt;
DEALLOCATE PREPARE area_stmt;
