-- Separate lifecycle. V1 recovery, assignment and deletes never touch these rows.
CREATE TABLE IF NOT EXISTS grab_order (
 id BIGINT PRIMARY KEY AUTO_INCREMENT,
 customer_id BIGINT NOT NULL, request_key VARCHAR(64) COLLATE utf8mb4_bin NOT NULL,
 merchant_id BIGINT NOT NULL, shop VARCHAR(64) NOT NULL, pickup VARCHAR(255) NOT NULL,
 lng DECIMAL(10,7) NOT NULL, lat DECIMAL(10,7) NOT NULL,
 recipient VARCHAR(64) NOT NULL, phone VARCHAR(20) NOT NULL, address VARCHAR(255) NOT NULL,
 fee DECIMAL(8,2) NOT NULL DEFAULT 6.00, rider_id BIGINT NULL,
 state VARCHAR(20) NOT NULL DEFAULT 'UNPAID', payment VARCHAR(16) NOT NULL DEFAULT 'UNPAID',
 opened_at DATETIME(6), deadline DATETIME(6), radius_km INT NOT NULL DEFAULT 1,
 turn INT NOT NULL DEFAULT 0, next_at DATETIME(6), reason VARCHAR(64),
 created_at DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6),
 updated_at DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6),
 UNIQUE(customer_id,request_key), INDEX(customer_id,id), INDEX(merchant_id,id), INDEX(rider_id,id),
 INDEX(state,deadline), INDEX(state,next_at),
 FOREIGN KEY(customer_id) REFERENCES app_account(id), FOREIGN KEY(merchant_id) REFERENCES merchant(id),
 FOREIGN KEY(rider_id) REFERENCES rider(id)
) DEFAULT CHARSET=utf8mb4;
CREATE TABLE IF NOT EXISTS grab_review (
 order_id BIGINT PRIMARY KEY, decision VARCHAR(16) NOT NULL DEFAULT 'PENDING',
 reviewer BIGINT, requested_at DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6), reviewed_at DATETIME(6),
 FOREIGN KEY(order_id) REFERENCES grab_order(id)
);
CREATE TABLE IF NOT EXISTS grab_notice (
 order_id BIGINT NOT NULL, rider_id BIGINT NOT NULL, turn INT NOT NULL,
 PRIMARY KEY(order_id,rider_id)
);
CREATE TABLE IF NOT EXISTS grab_round (
 order_id BIGINT NOT NULL, turn INT NOT NULL, radius_km INT NOT NULL, eligible INT NOT NULL,
 matched_at DATETIME(6) DEFAULT CURRENT_TIMESTAMP(6), PRIMARY KEY(order_id,turn)
);
