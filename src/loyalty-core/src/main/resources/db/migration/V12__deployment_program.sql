-- Pin the bank's effective policy on first boot. Subsequent changes require a reviewed migration.
CREATE TABLE deployment_program (
    program_id BIGINT PRIMARY KEY REFERENCES program(program_id),
    program_code TEXT NOT NULL UNIQUE,
    currency VARCHAR(3) NOT NULL,
    effective_from DATE NOT NULL
);
