-- Email for the profile and the password reset (FEATURES.md, B2; the owner's item 7).
-- Nullable: an account may exist without an address, and only a confirmed one is stored.

ALTER TABLE users ADD COLUMN email varchar(254);

-- One address restores one account. The partial index skips the rows without an email.
CREATE UNIQUE INDEX ux_users_email ON users (email) WHERE email IS NOT NULL;

-- Short-lived codes: confirming a saved address and replacing a forgotten password.
--
-- The code is stored as it is issued, not hashed, on purpose: it lives ten minutes, the
-- attempts column caps the guessing, and the admin panel has to show it when no SMTP
-- relay is configured — that is the fallback delivery of the hybrid mailer.
CREATE TABLE verification_codes (
    id         uuid PRIMARY KEY,
    user_id    uuid NOT NULL REFERENCES users(id) ON DELETE CASCADE,
    purpose    varchar(16) NOT NULL,
    code       varchar(6) NOT NULL,
    -- The address waiting for confirmation; null for a password reset.
    email      varchar(254),
    attempts   int NOT NULL DEFAULT 0,
    expires_at timestamptz NOT NULL,
    created_at timestamptz NOT NULL
);

CREATE INDEX ix_verification_user_purpose ON verification_codes (user_id, purpose);