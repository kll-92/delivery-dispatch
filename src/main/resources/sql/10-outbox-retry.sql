-- One atomic DDL. Pending legacy rows become eligible immediately.
SET @has_claim := (SELECT COUNT(*) FROM information_schema.COLUMNS
    WHERE TABLE_SCHEMA=DATABASE() AND TABLE_NAME='dispatch_outbox' AND COLUMN_NAME='claim_token');
SET @upgrade := IF(@has_claim=0,
    'ALTER TABLE dispatch_outbox
        ADD COLUMN claim_token CHAR(36) NULL,
        ADD COLUMN available_at DATETIME(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
        ADD COLUMN failures INT NOT NULL DEFAULT 0,
        ADD COLUMN last_error VARCHAR(96) NULL,
        ADD COLUMN deliver_at DATETIME(6) NULL,
        ADD INDEX idx_outbox_available(status,available_at,id)',
    'SELECT 1');
PREPARE upgrade_stmt FROM @upgrade;
EXECUTE upgrade_stmt;
DEALLOCATE PREPARE upgrade_stmt;
