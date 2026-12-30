CREATE TABLE IF NOT EXISTS account_lock (id INT PRIMARY KEY);
MERGE INTO account_lock KEY(id) VALUES(1);
CREATE TABLE IF NOT EXISTS accounts (
    id VARCHAR(20) PRIMARY KEY,
    username VARCHAR_IGNORECASE(32) NOT NULL UNIQUE,
    password_hash VARCHAR(100) NOT NULL,
    account_role VARCHAR(5) NOT NULL,
    enabled BOOLEAN NOT NULL DEFAULT TRUE,
    created_at BIGINT NOT NULL,
    last_login BIGINT
);
ALTER TABLE accounts ADD COLUMN IF NOT EXISTS initial_admin BOOLEAN NOT NULL DEFAULT FALSE;
-- Older databases have second-resolution timestamps. H2's row id breaks insertion-time ties.
UPDATE accounts SET initial_admin=TRUE
WHERE NOT EXISTS (SELECT 1 FROM accounts WHERE initial_admin)
  AND id=(SELECT id FROM accounts WHERE account_role='ADMIN' ORDER BY created_at, _ROWID_ LIMIT 1);

-- One session per login, retained for the lifetime of its refresh family.
CREATE TABLE IF NOT EXISTS login_sessions (
    sid VARCHAR(43) PRIMARY KEY,
    account_id VARCHAR(20) NOT NULL REFERENCES accounts(id) ON DELETE CASCADE,
    expires_at BIGINT NOT NULL,
    key_id VARCHAR(64) NOT NULL
);
CREATE INDEX IF NOT EXISTS sessions_by_account ON login_sessions(account_id);
CREATE TABLE IF NOT EXISTS remember_tokens (
    digest VARCHAR(64) PRIMARY KEY,
    sid VARCHAR(43) NOT NULL REFERENCES login_sessions(sid) ON DELETE CASCADE,
    consumed BOOLEAN NOT NULL DEFAULT FALSE
);
