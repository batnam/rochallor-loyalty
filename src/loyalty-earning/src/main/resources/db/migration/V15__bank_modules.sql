CREATE TABLE bank_module (
    bank text NOT NULL, id text NOT NULL, version integer NOT NULL, digest text NOT NULL,
    package jsonb NOT NULL, maker text NOT NULL, tested integer NOT NULL CHECK (tested >= 2),
    PRIMARY KEY (bank, id, version), UNIQUE (bank, digest)
);
CREATE TABLE module_access (
    bank text NOT NULL, digest text NOT NULL, program_id bigint NOT NULL,
    state text NOT NULL CHECK (state IN ('SUBMITTED','APPROVED','GRANTED','RETIRED','REVOKED')),
    checker text, history jsonb NOT NULL DEFAULT '[]',
    PRIMARY KEY (bank, digest, program_id),
    FOREIGN KEY (bank, digest) REFERENCES bank_module (bank, digest)
);
