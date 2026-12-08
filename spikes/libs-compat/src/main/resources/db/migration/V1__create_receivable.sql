CREATE TABLE receivable (
    id            BIGINT         NOT NULL PRIMARY KEY,
    receivable_no VARCHAR(64)    NOT NULL,
    amount        DECIMAL(18, 2) NOT NULL,
    status        VARCHAR(32)    NOT NULL,
    version       INT            NOT NULL DEFAULT 0,
    deleted       TINYINT        NOT NULL DEFAULT 0,
    created_at    DATETIME(3)    NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
    CONSTRAINT uk_receivable_no UNIQUE (receivable_no)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
