-- V4: Pretend Bank's own ledger, in its own schema (ARCHITECTURE.md 6.4 and Section 7). It lives in
-- db/bank, not db/migration, so that the checker-must-fail test, which runs db/migration into a
-- test-only schema, does not try to create this fixed schema a second time. Boot's Flyway runs both
-- locations in one history; the bank reaches these tables through its own pool of 3 connections.

CREATE SCHEMA bank;

-- One row per key (the engine's payment id). A VOIDED row is a tombstone that moved no money: once
-- it exists, any later charge with its key is refused. A void never changes a charge.
CREATE TABLE bank.charges (
    id                 uuid    PRIMARY KEY,
    key                uuid    NOT NULL,
    show_id            uuid,
    payer_ref          text,
    amount_coins       integer,
    status             text    NOT NULL,
    created_at_wall_ms bigint  NOT NULL,
    CONSTRAINT charges_one_per_key UNIQUE (key),
    CONSTRAINT charges_status CHECK (status IN ('CHARGED', 'REFUNDED', 'VOIDED')),
    CONSTRAINT charges_fields_match_status
        CHECK ((status = 'VOIDED') = (show_id IS NULL AND payer_ref IS NULL AND amount_coins IS NULL)),
    CONSTRAINT charges_amount CHECK (amount_coins > 0)
);

-- The payer query behind chargeCount.
CREATE INDEX charges_by_payer ON bank.charges (payer_ref, show_id);

-- One refund per charge.
CREATE TABLE bank.refunds (
    id                 uuid   PRIMARY KEY,
    charge_id          uuid   NOT NULL REFERENCES bank.charges (id),
    created_at_wall_ms bigint NOT NULL,
    CONSTRAINT refunds_one_per_charge UNIQUE (charge_id)
);

-- Callbacks still to send: two copies of each event, the second 1 to 3 s after the first. due_at is
-- wall-clock ms; copies_sent counts the copies the engine has acknowledged.
CREATE TABLE bank.outbox (
    event_id    uuid    PRIMARY KEY,
    charge_id   uuid    NOT NULL REFERENCES bank.charges (id),
    kind        text    NOT NULL,
    refund_id   uuid    REFERENCES bank.refunds (id),
    due_at      bigint  NOT NULL,
    copies_sent integer NOT NULL DEFAULT 0,
    CONSTRAINT outbox_kind CHECK (kind IN ('charge.succeeded', 'charge.refunded')),
    CONSTRAINT outbox_refund CHECK ((kind = 'charge.refunded') = (refund_id IS NOT NULL)),
    CONSTRAINT outbox_copies CHECK (copies_sent BETWEEN 0 AND 2)
);

CREATE INDEX outbox_due ON bank.outbox (due_at) WHERE copies_sent < 2;
