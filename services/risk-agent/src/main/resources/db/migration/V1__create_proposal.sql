-- T303: the agent's advice on one financing, waiting for a person (a FUNDER) to approve or reject it.
-- The financing_* columns are the snapshot the advice was given on; a decision on a financing that has
-- changed since is refused (status STALE). T304 adds the audit tables next to this one.
CREATE TABLE ra_proposal (
    id                   BIGINT        NOT NULL AUTO_INCREMENT,
    requested_by         VARCHAR(64)   NOT NULL,
    request_id           VARCHAR(128)  NOT NULL,
    run_id               CHAR(36)      NOT NULL,
    receivable_id        BIGINT        NOT NULL,
    financing_id         BIGINT        NOT NULL,
    financing_status     VARCHAR(32)   NOT NULL,
    financing_amount     DECIMAL(19,4) NOT NULL,
    financing_updated_at DATETIME(6)   NOT NULL,
    recommendation       VARCHAR(16)   NOT NULL,
    advice_json          TEXT          NOT NULL,
    status               VARCHAR(16)   NOT NULL,
    expires_at           DATETIME(6)   NOT NULL,
    decision             VARCHAR(16)   NULL,
    decided_by           VARCHAR(64)   NULL,
    decision_reason      VARCHAR(500)  NULL,
    scf_status           VARCHAR(32)   NULL,
    created_at           DATETIME(6)   NOT NULL,
    decided_at           DATETIME(6)   NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_ra_proposal_request (requested_by, request_id),
    KEY idx_ra_proposal_financing (financing_id, status)
);
