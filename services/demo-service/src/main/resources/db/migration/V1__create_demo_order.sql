CREATE TABLE demo_order (
    id         BIGINT      NOT NULL AUTO_INCREMENT,
    sku        VARCHAR(64) NOT NULL,
    quantity   INT         NOT NULL,
    created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    PRIMARY KEY (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
