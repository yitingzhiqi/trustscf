-- T107 four-way reconciliation (ADR-0013). Database trustscf_reconcile, owned by the reconcile service only.

-- Every version of every document that a source party submitted. A version is identified by its
-- canonical hash, so re-submitting the same content is a no-op, and two different contents under the
-- same document number are both kept (that is the dispute the chain arbitrates).
CREATE TABLE recon_document (
    id           BIGINT        NOT NULL AUTO_INCREMENT,
    batch_no     VARCHAR(40)   NOT NULL,
    doc_type     VARCHAR(16)   NOT NULL,
    doc_no       VARCHAR(40)   NOT NULL,
    source_party VARCHAR(16)   NOT NULL,
    order_no     VARCHAR(40)   NULL,
    invoice_no   VARCHAR(40)   NULL,
    quantity     INT           NULL,
    amount       DECIMAL(18,2) NULL,
    currency     CHAR(3)       NULL,
    issued_on    DATE          NULL,
    content_hash CHAR(64)      NOT NULL,
    created_at   DATETIME(6)   NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_recon_document_version (batch_no, doc_type, doc_no, content_hash)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

-- One row per distinct input of a batch: the fingerprint covers every document version, so running
-- again on unchanged input finds this row instead of producing a second result.
CREATE TABLE recon_run (
    id                BIGINT      NOT NULL AUTO_INCREMENT,
    batch_no          VARCHAR(40) NOT NULL,
    input_fingerprint CHAR(64)    NOT NULL,
    document_count    INT         NOT NULL,
    discrepancy_count INT         NOT NULL,
    created_at        DATETIME(6) NOT NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_recon_run_input (batch_no, input_fingerprint),
    KEY idx_recon_run_batch (batch_no, id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

CREATE TABLE recon_discrepancy (
    id            BIGINT        NOT NULL AUTO_INCREMENT,
    run_id        BIGINT        NOT NULL,
    seq           INT           NOT NULL,
    type          VARCHAR(40)   NOT NULL,
    order_no      VARCHAR(40)   NULL,
    invoice_no    VARCHAR(40)   NULL,
    quantity_diff INT           NULL,
    amount_diff   DECIMAL(20,2) NULL,
    currency      CHAR(3)       NULL,
    PRIMARY KEY (id),
    UNIQUE KEY uk_recon_discrepancy_seq (run_id, seq),
    CONSTRAINT fk_recon_discrepancy_run FOREIGN KEY (run_id) REFERENCES recon_run (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;

-- Documents involved in a discrepancy, with their order in the list.
CREATE TABLE recon_discrepancy_document (
    discrepancy_id BIGINT NOT NULL,
    position       INT    NOT NULL,
    document_id    BIGINT NOT NULL,
    PRIMARY KEY (discrepancy_id, position),
    CONSTRAINT fk_recon_dd_discrepancy FOREIGN KEY (discrepancy_id) REFERENCES recon_discrepancy (id),
    CONSTRAINT fk_recon_dd_document FOREIGN KEY (document_id) REFERENCES recon_document (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4 COLLATE = utf8mb4_bin;
