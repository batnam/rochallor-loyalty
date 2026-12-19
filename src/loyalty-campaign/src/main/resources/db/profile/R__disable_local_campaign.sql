-- Keep local demo data out of a newly provisioned bank profile. Preserve existing entries.
UPDATE drawing SET status='VOID'
WHERE drawing_id=1 AND campaign_id=1 AND status='OPEN' AND NOT EXISTS (SELECT 1 FROM drawing_entry)
  AND EXISTS (SELECT 1 FROM campaign WHERE campaign_id=1 AND program_id=1 AND name='Dining Double Points May');

UPDATE campaign SET status='ARCHIVED'
WHERE campaign_id=1 AND program_id=1 AND name='Dining Double Points May' AND status='LIVE'
  AND EXISTS (SELECT 1 FROM drawing WHERE drawing_id=1 AND campaign_id=1 AND status='VOID')
  AND NOT EXISTS (SELECT 1 FROM drawing_entry);
