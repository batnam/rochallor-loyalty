-- Only the E2E stack applies this limit.
INSERT INTO earn_source_cap (program_id, earn_source_code, daily_cap)
VALUES (1, 'TERM_DEPOSIT_OPENED', 30);
