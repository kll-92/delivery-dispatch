-- Seek within OPEN orders in the same order as the hall's id cursor.
SET @has_hall_index := (
    SELECT COUNT(*) FROM information_schema.STATISTICS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='grab_order'
    AND INDEX_NAME='idx_grab_state_id'
);
SET @add_hall_index := IF(@has_hall_index=0,
    'CREATE INDEX idx_grab_state_id ON grab_order(state,id)',
    'SELECT 1');
PREPARE hall_stmt FROM @add_hall_index;
EXECUTE hall_stmt;
DEALLOCATE PREPARE hall_stmt;
