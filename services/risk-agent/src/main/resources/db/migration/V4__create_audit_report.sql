-- T618: one row per sweep that compared the stored runs with the chain (ADR-0042). The reports are for people to
-- read. No sweep relies on an earlier one: whoever can edit ra_agent_run can edit these rows too.
CREATE TABLE ra_audit_report (
    id           BIGINT      NOT NULL AUTO_INCREMENT,
    status       VARCHAR(16) NOT NULL,
    started_at   DATETIME(6) NOT NULL,
    finished_at  DATETIME(6) NOT NULL,
    runs         INT         NOT NULL,
    intact       INT         NOT NULL,
    not_finished INT         NOT NULL,
    pending      INT         NOT NULL,
    unchecked    INT         NOT NULL,
    tampered     INT         NOT NULL,
    unreadable   INT         NOT NULL,
    missing      INT         NOT NULL,
    unanchored   INT         NOT NULL,
    PRIMARY KEY (id)
) DEFAULT CHARACTER SET utf8mb4;

CREATE TABLE ra_audit_finding (
    report_id         BIGINT      NOT NULL,
    seq               INT         NOT NULL,
    run_id            CHAR(36)    NOT NULL,
    problem           VARCHAR(16) NOT NULL,
    stored_sha256     VARCHAR(64) NULL,
    recomputed_sha256 CHAR(64)    NULL,
    ledger_status     VARCHAR(16) NULL,
    PRIMARY KEY (report_id, seq),
    CONSTRAINT fk_ra_audit_finding_report FOREIGN KEY (report_id) REFERENCES ra_audit_report (id)
) DEFAULT CHARACTER SET utf8mb4;
