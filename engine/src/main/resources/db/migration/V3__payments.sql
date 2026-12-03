-- V3: payments, the bank's callbacks, refunds and idempotency records (ARCHITECTURE.md 6.4,
-- Section 5 and Section 7). Pretend Bank keeps its own ledger in the schema `bank` (db/bank, V4);
-- there are no foreign keys between the two, so the end-of-show check compares the ledgers
-- instead of trusting a link (6.6).

-- One row per payment attempt for a hold. States only move forward, each move a conditional update:
-- PENDING -> UNKNOWN; PENDING | UNKNOWN -> CAPTURED | REFUND_DUE | CANCELLED; REFUND_DUE -> REFUNDED.
-- The payment's id is its key at the bank. Wall-clock columns (*_wall_ms, next_check_at) come from
-- the engine's injected clock, not from a show's clock, because the reconciler serves every show.
CREATE TABLE payments (
    id                 uuid    PRIMARY KEY,
    show_id            uuid    NOT NULL,
    buyer_id           uuid    NOT NULL,
    hold_id            uuid    NOT NULL,
    seat_id            integer NOT NULL,
    amount_coins       integer NOT NULL,
    status             text    NOT NULL DEFAULT 'PENDING',
    -- Whether its first bank call carried the staging header (the staged timeout of 6.4).
    staged             boolean NOT NULL DEFAULT false,
    -- Whether a bank call for it timed out or failed: recoveredFromTimeout, once it is captured.
    timed_out          boolean NOT NULL DEFAULT false,
    settled_by         text,
    refund_reason      text,
    attempts           integer NOT NULL DEFAULT 0,
    created_at_wall_ms bigint  NOT NULL,
    next_check_at      bigint  NOT NULL,
    -- Unix ms when it was settled: the ticket's purchase time, the same on every path.
    settled_at_wall_ms bigint,
    CONSTRAINT payments_status
        CHECK (status IN ('PENDING', 'UNKNOWN', 'CAPTURED', 'REFUND_DUE', 'REFUNDED', 'CANCELLED')),
    CONSTRAINT payments_settled_by CHECK (settled_by IN ('answer', 'retry', 'callback', 'reconciler')),
    CONSTRAINT payments_refund_reason
        CHECK (refund_reason IN ('hold_lost', 'seat_has_ticket', 'buyer_has_ticket')),
    CONSTRAINT payments_amount CHECK (amount_coins > 0),
    CONSTRAINT payments_attempts CHECK (attempts >= 0),
    -- A settled payment names the path that settled it and when; a refund also names its reason.
    -- An open or cancelled payment names none of them.
    CONSTRAINT payments_fields_match_status CHECK (CASE
        WHEN status IN ('PENDING', 'UNKNOWN', 'CANCELLED')
            THEN settled_by IS NULL AND refund_reason IS NULL AND settled_at_wall_ms IS NULL
        WHEN status = 'CAPTURED'
            THEN settled_by IS NOT NULL AND refund_reason IS NULL AND settled_at_wall_ms IS NOT NULL
        ELSE settled_by IS NOT NULL AND refund_reason IS NOT NULL AND settled_at_wall_ms IS NOT NULL
    END),
    -- What a ticket refers to, so that a ticket can only name a payment for its own show, buyer and
    -- seat.
    CONSTRAINT payments_of_ticket UNIQUE (id, show_id, buyer_id, seat_id),
    CONSTRAINT payments_buyer FOREIGN KEY (show_id, buyer_id) REFERENCES buyers (show_id, id),
    CONSTRAINT payments_seat FOREIGN KEY (show_id, seat_id) REFERENCES seats (show_id, seat_id)
);

-- One live payment per hold, whatever idempotency keys the client sends (6.4). A cancelled one
-- (voided at the bank, so it never moved money) leaves the hold free for a new payment.
CREATE UNIQUE INDEX payments_one_live_per_hold ON payments (hold_id) WHERE status <> 'CANCELLED';

-- The reconciler's lease (6.4).
CREATE INDEX payments_due ON payments (status, next_check_at);

-- V2 left tickets.payment_id without a foreign key until payments existed.
ALTER TABLE tickets
    ADD CONSTRAINT tickets_payment FOREIGN KEY (payment_id, show_id, buyer_id, seat_id)
        REFERENCES payments (id, show_id, buyer_id, seat_id);

-- Each callback from the bank is recorded once: a second copy of an event finds its row and stops.
-- received_at_ms is show time.
CREATE TABLE payment_events (
    event_id       uuid   PRIMARY KEY,
    payment_id     uuid   NOT NULL REFERENCES payments (id),
    kind           text   NOT NULL,
    received_at_ms bigint NOT NULL,
    CONSTRAINT payment_events_kind CHECK (kind IN ('charge.succeeded', 'charge.refunded'))
);

-- The engine's record of each refund the bank confirmed: one per payment.
CREATE TABLE refunds (
    id             uuid PRIMARY KEY,
    payment_id     uuid NOT NULL REFERENCES payments (id),
    bank_refund_id uuid NOT NULL,
    reason         text NOT NULL,
    CONSTRAINT refunds_one_per_payment UNIQUE (payment_id),
    CONSTRAINT refunds_reason CHECK (reason IN ('hold_lost', 'seat_has_ticket', 'buyer_has_ticket'))
);

-- Idempotency keys (Section 5): one row per scope (the buyer, or the visitor hash for POST /shows)
-- and key. A claimed row carries the claim's token and when the claim runs out (wall clock, ms); a
-- final answer is stored to be replayed. Only the claim that holds the token may finish the row,
-- so a request whose claim was taken over cannot overwrite the new owner's answer.
CREATE TABLE idempotency_records (
    scope           text    NOT NULL,
    key             text    NOT NULL,
    method_path     text    NOT NULL,
    request_hash    text    NOT NULL,
    state           text    NOT NULL,
    claimed_until   bigint,
    claim_token     uuid,
    resource_id     uuid,
    response_status integer,
    response_body   text,
    CONSTRAINT idempotency_records_pkey PRIMARY KEY (scope, key),
    CONSTRAINT idempotency_records_state CHECK (state IN ('in_progress', 'retryable', 'done')),
    CONSTRAINT idempotency_records_fields_match_state CHECK (CASE state
        WHEN 'in_progress' THEN claimed_until IS NOT NULL AND claim_token IS NOT NULL
                                AND response_status IS NULL AND response_body IS NULL
        WHEN 'retryable' THEN claimed_until IS NULL AND claim_token IS NULL
                              AND response_status IS NULL AND response_body IS NULL
        ELSE claimed_until IS NULL AND claim_token IS NULL
             AND response_status IS NOT NULL AND response_body IS NOT NULL
    END)
);
