-- Preserve completed drawings. Open legacy entries require reconciliation before a draw.
ALTER TABLE drawing_entry ADD COLUMN settlement varchar(12) NOT NULL DEFAULT 'PENDING'
    CHECK (settlement IN ('PENDING', 'COMMITTED', 'CANCELLED'));
ALTER TABLE drawing_entry ADD COLUMN ledger_entry_id bigint UNIQUE;
UPDATE drawing_entry e SET settlement='COMMITTED' FROM drawing d
 WHERE d.drawing_id=e.drawing_id AND d.status <> 'OPEN';
CREATE INDEX pending_drawing_entries ON drawing_entry(drawing_id) WHERE settlement='PENDING';
