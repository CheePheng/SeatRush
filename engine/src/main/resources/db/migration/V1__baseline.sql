-- V1, the baseline: one small table, so that Flyway has a migration to apply and the tests can
-- see that it ran. The booking tables (shows, buyers, seats, tickets) arrive in V2.
CREATE TABLE schema_baseline (
    id   smallint PRIMARY KEY CHECK (id = 1),
    note text     NOT NULL
);

INSERT INTO schema_baseline (id, note) VALUES (1, 'Seat Rush engine schema');
