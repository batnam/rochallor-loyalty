# Open items — v1 earning vocabulary

Use this list to confirm bank-specific mappings and distinguish proposed earning sources from the five seeded sources.

## 1. Cross-team — Payment Hub enum vocabulary

**Resolved for the platform contract.** The bank adapter maps native vocabulary to the [versioned ingress contract](../asyncapi/INGRESS-CONTRACT.md). The [SDK](https://github.com/batnam/rochallor-loyalty/tree/main/sdk) illustrates card mapping. Use these questions during discovery with a real bank. They do not block the synthetic deployments.

| ID | Question | Owner | Blocks |
|---|---|---|---|
| OI-PH-1 | Which native values correspond to bill payment, transfer, P2P, QR and top-up? | Bank payments team | Adapter mapping to canonical `paymentType`. Map unclassified values to `OTHER` and review the fallback. |
| OI-PH-2 | Is a biller category available at settlement? | Bank payments team | Reliable use of the optional `billerCategory` field in category-specific rules |
| OI-PH-3 | Can the bank distinguish transfers to the same owner? | Bank payments team | More selective exclusions. The example DSL excludes P2P by `paymentType`. |
| OI-PH-4 | Can the adapter distinguish airtime, wallet and prepaid-card loads? | Bank payments team | Future targeted exclusions on top-ups |
| OI-T24-1 | Which bank event proves a term deposit was opened? | Core banking adapter team | Publish one settled term-deposit ingress event with the original time and customer key. |

Validate the mapping with the bank owner for every enabled channel. Preserve posted time, original payment references, customer key and currency. Exercise duplicates, early refunds and a purchase that predates enrollment.

## 2. Scope — deferred Earn Source families

These are **deliberately out of v1 scope**; listed here so they aren't forgotten.

| ID | Family | What it adds |
|---|---|---|
| OI-DEF-1 | Engagement events such as `OPT_IN_BONUS` | Would require a new producer. Mobile currently emits no earn events. The [welcome example](sample-dsl-library.md#27-welcome-bonus-onetimejson-one-time-award-via-a-lifetime-cap) uses `CARD_SPEND` and a lifetime ceiling of `perMemberPerRule: 1000` points for a fixed 1,000-point award. |
| OI-DEF-2 | State-derived earning (`BALANCE_THRESHOLD` proper semantics + `MIN_BALANCE_HELD` aggregation) | Core Banking Adapter `AccountBalanceSnapshot` cadence verification; `loyalty-earning` scheduled job emitting synthetic events on the canonical topic with deterministic `eventId = hash(memberId + source + windowKey)`. |
| OI-DEF-3 | Referral subsystem (`REFERRAL_COMPLETED`) | Two-phase `referral_pending` table; validator job confirming referee completes eKYC + first qualifying transaction within N days; anti-loop / anti-collusion rules. Likely a separate context, not an Earn Source. |
| OI-DEF-4 | Card-spend pre-settle pending balance | Two-state `Pending → Cleared` Ledger entries with `CardAuthorized` triggering the pending entry; only reopen if chargeback rates prove materially higher than v1 baseline assumes. |
| OI-DEF-5 | Active-inquiry contingency service (`loyalty-integration-poller`) | Separate stateful service polling upstreams that emit no events. Not needed for the v1 HBP deployment (all v1 producers emit events). May be needed for future Host Bank deployments. |

## 3. Detailed design

| ID | Item |
|---|---|
| OI-DD-1 | **Latency SLO per-hop budget**: the ≤ 30s p99 end-to-end target (producer emit → balance visible) is pinned. Detailed-design follow-up: allocate sub-budgets to Kafka MSK lag, Bridge translation, Rule Engine evaluation, Ledger insert, Member projection update. Drives Prometheus SLI targets and alert thresholds. |
| OI-DD-2 | **Push-notification on `CardAuthorized`**: product-side decision and `notification-service` integration to deliver the "ting-ting" UX in lieu of a pre-settle ledger state. Not a Loyalty-platform change; coordinated with the Mobile App + notification team. |

## Updating this document

Record the bank, supported capability, schema version, decision owner and contract evidence for each closed item.
