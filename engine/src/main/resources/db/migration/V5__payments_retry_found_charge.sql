-- V5 (from M3's second review): whether the retry that captured a payment found the charge an
-- earlier try had made (Pretend Bank answered replayed: true), or made the charge itself because no
-- earlier try had charged the key (the first call never reached the bank). The 201 says it
-- (retryFoundCharge, ARCHITECTURE.md Section 5), and every answer about the payment reads it from
-- here, so they all agree. A new migration, not an edit of V3: applied migrations stay as they are.
ALTER TABLE payments ADD COLUMN retry_found_charge boolean;

-- Set when, and only when, a retry captures the payment.
ALTER TABLE payments ADD CONSTRAINT payments_retry_found_charge
    CHECK ((retry_found_charge IS NOT NULL) = (status = 'CAPTURED' AND settled_by = 'retry'));
