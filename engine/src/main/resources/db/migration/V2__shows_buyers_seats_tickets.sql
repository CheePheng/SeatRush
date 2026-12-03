-- V2: shows, buyers, seats and tickets (ARCHITECTURE.md Section 7; the seat rules of 6.3 and 6.5).
-- Every show has its own rows, and nothing is deleted: the database lives until the container
-- sleeps. Constraints are named, because the engine tells them apart by name (6.4) and the
-- checker-must-fail test drops some of them in a test-only copy of this schema (6.5).
-- payments, refunds and the bank schema arrive with M3.

CREATE TABLE shows (
    id               uuid     PRIMARY KEY,
    seed             bigint   NOT NULL,
    settings_version integer  NOT NULL,
    status           text     NOT NULL DEFAULT 'RUNNING',
    speed            smallint NOT NULL DEFAULT 1,
    doors_open_at_ms bigint   NOT NULL,
    ended_at_ms      bigint,
    end_reason       text,
    visitor_buyer_id uuid,
    visitor_hash     text,
    CONSTRAINT shows_status CHECK (status IN ('RUNNING', 'ENDED')),
    CONSTRAINT shows_speed CHECK (speed IN (1, 8)),
    CONSTRAINT shows_end_reason
        CHECK (end_reason IN ('sold_out', 'time_cap', 'visitor_left', 'replaced', 'quiet')),
    CONSTRAINT shows_ended
        CHECK ((status = 'ENDED') = (ended_at_ms IS NOT NULL AND end_reason IS NOT NULL))
);

-- The queue's record (6.2); the live queue is in the engine's memory. The queue columns (place,
-- admission_seq, the estimate and the outcome) are written from M4. No token is stored.
CREATE TABLE buyers (
    id                   uuid    PRIMARY KEY,
    show_id              uuid    NOT NULL REFERENCES shows (id),
    kind                 text    NOT NULL,
    arrived_at_ms        bigint  NOT NULL,
    place                integer,
    admission_seq        integer,
    admitted_at_ms       bigint,
    first_estimate_ms    bigint,
    estimate_basis       text,
    wait_overlapped_skip boolean NOT NULL DEFAULT false,
    outcome              text,
    CONSTRAINT buyers_kind CHECK (kind IN ('VISITOR', 'BOT', 'LOAD')),
    CONSTRAINT buyers_estimate_basis CHECK (estimate_basis IN ('measured', 'gate_rate', 'none')),
    -- What seats and tickets refer to, so that they can only name a buyer of their own show.
    CONSTRAINT buyers_of_show UNIQUE (show_id, id),
    -- One place per buyer, and one admission per sequence number (6.2, 6.6).
    CONSTRAINT buyers_one_place UNIQUE (show_id, place),
    CONSTRAINT buyers_one_admission UNIQUE (show_id, admission_seq)
);

-- One row per seat of a show. A seat changes state only through the conditional updates of 6.3 and
-- 6.4 (layer 1 of 6.5). The CHECK below refuses a row whose fields disagree with its status: a held
-- seat names its hold, a free one names nothing, and a sold seat is sold to the buyer who held it.
CREATE TABLE seats (
    show_id         uuid     NOT NULL REFERENCES shows (id),
    seat_id         integer  NOT NULL,
    best_rank       integer  NOT NULL,
    status          text     NOT NULL DEFAULT 'FREE',
    hold_id         uuid,
    held_by         uuid,
    held_until_ms   bigint,
    hold_extensions integer  NOT NULL DEFAULT 0,
    sold_to         uuid,
    CONSTRAINT seats_pkey PRIMARY KEY (show_id, seat_id),
    -- One seat per rank, so that "the best free seat" (ORDER BY best_rank) is always one seat.
    CONSTRAINT seats_one_per_rank UNIQUE (show_id, best_rank),
    CONSTRAINT seats_status CHECK (status IN ('FREE', 'HELD', 'SOLD')),
    CONSTRAINT seats_extensions CHECK (hold_extensions >= 0),
    CONSTRAINT seats_fields_match_status CHECK (CASE status
        WHEN 'FREE' THEN hold_id IS NULL AND held_by IS NULL AND held_until_ms IS NULL
                         AND sold_to IS NULL
        WHEN 'HELD' THEN hold_id IS NOT NULL AND held_by IS NOT NULL AND held_until_ms IS NOT NULL
                         AND sold_to IS NULL
        ELSE hold_id IS NOT NULL AND held_by IS NOT NULL AND held_until_ms IS NOT NULL
             AND sold_to IS NOT NULL AND sold_to = held_by
    END),
    CONSTRAINT seats_held_by_buyer FOREIGN KEY (show_id, held_by) REFERENCES buyers (show_id, id),
    CONSTRAINT seats_sold_to_buyer FOREIGN KEY (show_id, sold_to) REFERENCES buyers (show_id, id)
);

-- One held seat per buyer (6.3). A hold first frees the buyer's own hold if it has run out.
CREATE UNIQUE INDEX seats_one_hold_per_buyer ON seats (show_id, held_by) WHERE status = 'HELD';

-- Layer 2 of 6.5: whatever the booking code does, the database refuses a second ticket for a seat
-- (the primary key, tickets_one_per_seat), a second ticket for a buyer, and a second ticket for a
-- payment. The ticket's id is its short code: three random characters and the seat ("7Q4-F12"),
-- unique within its show because the seat is. payment_id gets its foreign key with payments in M3.
CREATE TABLE tickets (
    show_id      uuid    NOT NULL,
    seat_id      integer NOT NULL,
    id           text    NOT NULL,
    buyer_id     uuid    NOT NULL,
    payment_id   uuid    NOT NULL,
    issued_at_ms bigint  NOT NULL,
    CONSTRAINT tickets_one_per_seat PRIMARY KEY (show_id, seat_id),
    CONSTRAINT tickets_one_per_buyer UNIQUE (show_id, buyer_id),
    CONSTRAINT tickets_one_per_payment UNIQUE (payment_id),
    CONSTRAINT tickets_seat FOREIGN KEY (show_id, seat_id) REFERENCES seats (show_id, seat_id),
    CONSTRAINT tickets_buyer FOREIGN KEY (show_id, buyer_id) REFERENCES buyers (show_id, id)
);
