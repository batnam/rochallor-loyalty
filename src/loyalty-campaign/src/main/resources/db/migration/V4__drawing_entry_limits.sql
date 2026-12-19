ALTER TABLE drawing
    ADD COLUMN entry_budget INTEGER CHECK (entry_budget > 0),
    ADD COLUMN entries_per_member INTEGER CHECK (entries_per_member > 0);
CREATE INDEX drawing_member_entries ON drawing_entry(drawing_id, member_id);
