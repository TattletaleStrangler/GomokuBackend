-- Rematch offers (FEATURES.md): a rematch is a proposal with an answer, exactly like a
-- draw, so a tap on "Сыграть ещё" does not commit the opponent to anything. The room the
-- offer opens is still an ordinary private game; these columns remember who offered it,
-- until when the answer counts, and how many attempts each player has spent. A refusal
-- or a timeout costs one attempt, a withdrawal costs none.

ALTER TABLE games ADD COLUMN rematch_requested_by uuid;

ALTER TABLE games ADD COLUMN rematch_deadline timestamptz;

ALTER TABLE games ADD COLUMN rematch_count_black integer NOT NULL DEFAULT 0;

ALTER TABLE games ADD COLUMN rematch_count_white integer NOT NULL DEFAULT 0;

COMMENT ON COLUMN games.rematch_requested_by IS
    'Who offered a rematch; null when no offer is pending.';

-- A refusal and a timeout spend an attempt, so the offer cannot be used to pester the
-- opponent; withdrawing one''s own offer does not.
COMMENT ON COLUMN games.rematch_count_black IS
    'Rematch offers refused or timed out for black; withdrawals are not counted.';

COMMENT ON COLUMN games.rematch_count_white IS
    'Rematch offers refused or timed out for white; withdrawals are not counted.';
