CREATE TABLE query_tasks (
    id VARCHAR(36) PRIMARY KEY,
    owner_id VARCHAR(70) NOT NULL,
    idempotency_key VARCHAR(128),
    created_at BIGINT NOT NULL,
    status VARCHAR(32) NOT NULL,
    snapshot LONGTEXT NOT NULL,
    CONSTRAINT uq_task_owner_key UNIQUE (owner_id, idempotency_key)
);

CREATE INDEX idx_task_owner_created ON query_tasks (owner_id, created_at);

CREATE TABLE query_usage (
    root_id VARCHAR(36) NOT NULL,
    call_id VARCHAR(36) NOT NULL,
    payload TEXT NOT NULL,
    PRIMARY KEY (root_id, call_id)
);
