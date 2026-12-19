-- Canonical numeric CIFs keep their v1 number. Allocate opaque keys in a disjoint range.
CREATE SEQUENCE mapped_customer_id AS BIGINT INCREMENT BY -1 START WITH -1 MAXVALUE -1;
CREATE TABLE customer_identity (
    customer_id BIGINT PRIMARY KEY DEFAULT nextval('mapped_customer_id'),
    source VARCHAR(32) COLLATE "C" NOT NULL,
    external_id VARCHAR(128) COLLATE "C" NOT NULL,
    UNIQUE (source, external_id)
);

INSERT INTO customer_identity(customer_id, source, external_id)
SELECT DISTINCT customer_id, 'CIF', customer_id::text FROM member;
SELECT setval('mapped_customer_id', min(customer_id), true)
FROM customer_identity HAVING min(customer_id) < 0;

CREATE TABLE deployment_identity (
    singleton BOOLEAN PRIMARY KEY DEFAULT true CHECK (singleton),
    bank_id VARCHAR(31) NOT NULL,
    source VARCHAR(32) NOT NULL,
    id_format VARCHAR(8) NOT NULL
);
