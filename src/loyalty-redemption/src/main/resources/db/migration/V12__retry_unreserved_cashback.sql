-- Give exhausted pre-dispatch orders one bounded pass through Core's order fence.
-- Never reopen a dispatch claim, a bank decision, or a terminal order.
UPDATE redemption_saga SET check_count=0, next_check=now()
WHERE reward_type_code='CASHBACK' AND order_id IS NOT NULL AND status='RESERVED'
  AND reservation_id IS NULL AND payout_decision IS NULL AND payment_ref IS NULL
  AND ledger_entry_id IS NULL AND external_ref IS NULL AND next_check IS NULL;
