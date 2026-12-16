ALTER TABLE labs
    ADD COLUMN decision_reason text CHECK (
        decision_reason IS NULL OR (status = 'REJECTED' AND char_length(decision_reason) BETWEEN 1 AND 300)
    ),
    ADD COLUMN approval_hold_reason text CHECK (char_length(approval_hold_reason) BETWEEN 1 AND 300);

ALTER TABLE audit_events ADD COLUMN reason text CHECK (char_length(reason) BETWEEN 1 AND 300);
