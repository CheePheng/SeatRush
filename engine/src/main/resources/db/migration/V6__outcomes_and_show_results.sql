-- V6 (M4): the buyers' outcomes and the end-of-show check's results (ARCHITECTURE.md 6.6, Section 7).
-- A new migration, not an edit of V2: applied migrations stay as they are.

-- How a buyer's show ended for them. V2 left it without a CHECK until M4 set its values.
ALTER TABLE buyers ADD CONSTRAINT buyers_outcome
    CHECK (outcome IN ('ticket', 'sold_out', 'gave_up', 'turn_lost', 'hold_lost', 'stopped', 'left'));

-- A show the engine had to stop on a problem of its own ends with the reason error (Appendix A: "The
-- ticket server hit a problem and stopped this show.").
ALTER TABLE shows DROP CONSTRAINT shows_end_reason;
ALTER TABLE shows ADD CONSTRAINT shows_end_reason
    CHECK (end_reason IN ('sold_out', 'time_cap', 'visitor_left', 'replaced', 'quiet', 'error'));

-- One row per checked show: the result the page shows on the ticket's stub, as JSON (6.6), and when
-- it was checked (Unix ms, the engine's wall clock).
CREATE TABLE show_results (
    show_id    uuid   PRIMARY KEY REFERENCES shows (id),
    result     jsonb  NOT NULL,
    checked_at bigint NOT NULL
);
