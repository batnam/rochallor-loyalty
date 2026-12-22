# Rochallor Loyalty Platform — Data Catalogue

## Policy storage

| Owner | Migrations | State and recovery |
|---|---|---|
| Earning | V8–V14 | `earning_rule.policy_epoch` groups usage across revisions. `policy_decision` stores the scoped facts, outcome, staged delivery and optional minimum retention deadline. `policy_fact` stores source observations with the units declared at capture. `cap_history` preserves closed counters. `returnable_grant` and `cap_release` track restored usage. `fact_upgrade` holds the simulated selection and approval receipt. |
| Core | V17–V22 | `payment_excluded_target` closes ineligible targets. `payment_grant`, `recovery_shortfall` and `partial_award_history` retain grant terms and corrections. Approval types include `FACT_UPGRADE` and `EXPIRY_CHANGE`. `expiry_conversion` and `identity_reverification` retain separate evidence. |
| Core | V23–V25 | `approval_request` binds the submission key to the original request, revision and frozen approval requirements. `rule_workflow_route` selects the coordinator for new rule requests. `rule_workflow` is the transactional outbox and pinned instance link. |
| Core | V26–V27 | Preserve FIFO allocations and closure receipts. Each closure review identifies one original award. An approved correction links its adjustment to that review. |
| Core | V28 | `cashback_reservation_fence` prevents a delayed reserve from creating a hold after a cashback order was cancelled. Preserve these keys across restores. |
| Earning | V15–V16 | `bank_module` stores immutable packages. `module_access` records decisions for each Program. `policy_fact.source_ref` identifies the original observation. |
| Redemption | V8 | `reward.activation_receipts` maps each accepted approval request to its revision. Replaying the approval cannot change the current price. |
| Redemption | V9 | `voucher_workflow` records the opaque reference, pinned version, instance, evidence and retry state for new third-party vouchers. |
| Redemption | V10–V11 | `voucher_inbox` retains partner evidence until a saga can be matched. `redemption_saga.drawing_params` preserves the original drawing request until Campaign acknowledges settlement. |
| Redemption | V12 | Requeue exhausted cashback orders without a recorded hold, dispatch or decision for a bounded recovery cycle. Deploy Core V28 first. |
| Campaign | V4 | Each drawing can bind a total entry budget and a per-member limit. |
| Campaign | V5 | `drawing_entry.settlement` records the outcome for each saga. A new committed entry references a unique Core debit in `ledger_entry_id`. |

Treat observed facts and approval references as restricted operational data. Review the [policy runbook](../dsl/business-policies.md) before replay or retention changes. The migrations are authoritative for column types and indexes.

## 1. Scope & sources of truth

The [architecture](../enterprise-architect.md) describes the conceptual model. This inventory covers **67 application tables** from **61 migrations** for PostgreSQL 16. It excludes Flyway metadata and the separate [Engine database](../guides/workflow-engine.md), which Engine manages independently. Each backend owns a separate database in the running platform. Use the versioned SQL in §10 for types, constraints, indexes, seeds, backfills and triggers.

| Owner | Migration baseline | Tables | System of record |
|---|---|---:|---|
| Core | V28 | 32 | Bank identity, programs, consent, members, balances, grants, refunds, holds, approvals, workflow links and fraud alerts |
| Earning | V16 | 17 | Source definitions, earning rules, module grants, caps, frozen input and delivery state |
| Redemption | V12 | 11 | Reward terms, stock, orders, bank outcomes, voucher evidence, workflow links and pending drawing deliveries |
| Campaign | V5 | 7 | Campaigns, drawings, entry settlements and winners |

## 2. Conventions

Each inventory row shows primary key columns and all remaining columns in database order. A dash denotes an empty column group. References to another service’s IDs are logical. Each owner updates its own database. Use service contracts or reconciliation extracts across databases.

### Sensitivity legend

| Class | Examples | Handling |
|---|---|---|
| Financial | Ledger, grants, refunds, reservations, inventory and orders | Restrict reads and preserve the audit trail. Correct the ledger with compensating entries. |
| Identity and credentials | External references, enrollment history, approval evidence, account data | Treat IDs as sensitive even when pseudonymous. Restrict extracts, use synthetic fixtures and redact decision proofs and account material. |
| Policy | Program terms, tiers, rules, reward prices, campaign limits | Control revisions and retain attribution for economic changes. |
| Operations | Outbox, deduplication, worker leases and event logs | Keep pending work and replay evidence during recovery. Recreate scheduler leases according to the restore procedure. |

## 3. `loyalty-core`

Core owns each bank’s registered programs, identity mapping, calendar and terms. A customer can have one `member` per program. Resolve external identifiers through `customer_identity`. `membership_history` supplies enrollment intervals for transaction-time eligibility. There is no `member_program` junction.

`point_ledger` is append-only. Member balances and cohorts are projections. Ordinary `HELD` reservations stop protecting allocations at their deadline, even before the sweeper runs. Protected `RECONCILING` holds remain reserved until payment is resolved. A receipt with zero grants belongs to a program. A `payment_without_target` record covers a source event with no eligible program. Refunds arriving first can wait for grants. Each `payment_refund_target` associates recovery with the original program.

`approval_request` records the actors, target and decision state. New proofs are fingerprinted. Preserve legacy decisions through migration and expose only public references. `fraud_alert` stores the per-member projection of Bridge alerts.

| Table | Primary key | Other columns |
|---|---|---|
| `approval_request` | `approval_request_id` | `member_id`, `program_id`, `request_type`, `qualifying_delta`, `redeemable_delta`, `reason`, `status`, `bep_approval_ref`, `ledger_entry_id`, `created_at`, `updated_at`, `requested_by`, `decided_by`, `target_id`, `target_version`, `submission_bank`, `submission_key`, `expected_version`, `rule_requirements`, `closure_review_id` |
| `cashback_reservation_fence` | `idempotency_key` | `created_at` |
| `core_audit_log` | `audit_id` | `actor_keycloak_id`, `action`, `entity_type`, `entity_id`, `before_json`, `after_json`, `occurred_at`, `prev_hash`, `row_hash` |
| `customer_identity` | `customer_id` | `source`, `external_id` |
| `deployment_identity` | `singleton` | `bank_id`, `source`, `id_format`, `business_zone` |
| `deployment_program` | `program_id` | `program_code`, `currency`, `effective_from` |
| `expiry_conversion` | `request_id` | `program_id`, `cohort_id`, `remaining`, `original`, `proposed`, `grace_days`, `approved_at`, `notice_ref`, `notified_at`, `effective_at`, `applied_at` |
| `fraud_alert` | `alert_id` | `event_id`, `member_id`, `anomaly_type`, `observed_rate`, `threshold`, `detected_at` |
| `identity_reverification` | `receipt` | `customer_id`, `verified_at`, `received_at` |
| `late_member_closure` | `member_id`, `closed_from` | `recorded_at` |
| `member` | `member_id` | `program_id`, `customer_id`, `status`, `redeemable_balance`, `qualifying_balance`, `current_tier_code`, `tcs_version_accepted`, `enrolled_at`, `updated_at` |
| `member_closure_receipt` | `event_id` | `customer_id`, `occurred_at` |
| `membership_history` | `id` | `member_id`, `observed_at`, `legacy_baseline`, `status`, `tier_code` |
| `outbox` | `id` | `aggregate_type`, `event_type`, `topic`, `partition_key`, `payload`, `status`, `created_at`, `sent_at` |
| `partial_award_history` | `id` | `event_id`, `program_id`, `request`, `superseded_at` |
| `payment_clawback` | `refund_id`, `original_entry_id` | `reversed_entry_id` |
| `payment_earn` | `event_id`, `program_id` | `customer_id`, `member_id`, `currency`, `amount_minor`, `refunded_minor`, `fully_reversed`, `request`, `created_at` |
| `payment_excluded_target` | `event_id`, `program_id` | `resolved_at` |
| `payment_grant` | `entry_id` | `event_id`, `proportional`, `program_id`, `floor_qualifying`, `floor_redeemable`, `restore_cap` |
| `payment_refund` | `id` | `reversal_id`, `original_id`, `customer_id`, `amount`, `currency`, `status`, `reason`, `conflicting_replay`, `created_at`, `resolved_at` |
| `payment_refund_target` | `refund_id`, `program_id` | `member_id`, `status`, `reason`, `resolved_at` |
| `payment_without_target` | `event_id` | `customer_id`, `currency`, `amount_minor`, `refunded_minor`, `fully_reversed`, `request` |
| `point_cohort` | `cohort_id` | `entry_id`, `member_id`, `program_id`, `original_amount`, `consumed_amount`, `expired_amount`, `earned_at`, `expires_at` |
| `point_ledger` | `entry_id` | `member_id`, `program_id`, `entry_type`, `qualifying_delta`, `redeemable_delta`, `source_ref`, `reason`, `earn_source_code`, `currency`, `approval_request_id`, `occurred_at`, `created_at` |
| `point_reservation` | `reservation_id` | `member_id`, `program_id`, `points`, `reward_id`, `status`, `external_ref`, `idempotency_key`, `held_until`, `created_at`, `updated_at` |
| `program` | `program_id` | `program_code`, `qualifying_metric`, `expiry_months`, `current_tcs_version`, `created_at`, `tcs_version_effective_at` |
| `recovery_shortfall` | `id` | `refund_id`, `entry_id`, `qualifying`, `redeemable` |
| `reservation_cohort` | `reservation_id`, `cohort_id` | `points` |
| `rule_workflow` | `request_id` | `bank`, `program_id`, `mode`, `owner`, `definition_id`, `definition_version`, `business_key`, `event_id`, `instance_id`, `step_execution`, `state`, `next_check`, `opened_at`, `last_error`, `completed_at` |
| `rule_workflow_route` | `bank`, `program_id` | `mode`, `owner`, `definition_version` |
| `shedlock` | `name` | `lock_until`, `locked_at`, `locked_by` |
| `tier` | `tier_id` | `program_id`, `tier_code`, `ordinal`, `qualifying_threshold`, `expiry_months_override`, `earn_multiplier` |

## 4. `loyalty-earning`

`earn_event_log` retains source facts and the original evaluation inputs. The target key in `idempotency_key` protects the saved grant request. Cap consumption and preparation commit together, separately from the Core call. Acknowledgment and outbox staging share a local transaction. An incomplete delivery resumes without expanding the target set.

| Table | Primary key | Other columns |
|---|---|---|
| `bank_module` | `bank`, `id`, `version` | `digest`, `package`, `maker`, `tested` |
| `cap_counter` | `program_id`, `rule_id`, `member_id`, `window_key` | `remaining`, `expires_at`, `created_at` |
| `cap_history` | `program_id`, `rule_id`, `member_id`, `window_key` | `remaining`, `expires_at`, `created_at` |
| `cap_release` | `release_id` | `source_ref`, `points` |
| `earn_event_log` | `event_id` | `source`, `customer_id`, `payload`, `occurred_at`, `received_at`, `resolution`, `target_snapshot`, `next_resolution` |
| `earn_source` | `earn_source_id` | `earn_source_code`, `display_name`, `active_by_default`, `created_at` |
| `earn_source_cap` | `program_id`, `earn_source_code` | `daily_cap`, `monthly_cap`, `lifetime_cap`, `created_at` |
| `earning_audit_log` | `audit_id` | `actor_keycloak_id`, `action`, `entity_type`, `entity_id`, `before_json`, `after_json`, `occurred_at`, `prev_hash`, `row_hash` |
| `earning_rule` | `rule_id` | `program_id`, `earn_source_id`, `dsl_json`, `version`, `status`, `effective_from`, `effective_to`, `campaign_id`, `created_at`, `updated_at`, `activation_request_id`, `policy_epoch` |
| `fact_upgrade` | `upgrade_id` | `program_id`, `maker`, `created_at`, `proposal`, `activation_request_id`, `applied_at` |
| `idempotency_key` | `event_id`, `program_id` | `member_id`, `processed_at`, `pending_request`, `next_attempt`, `rule_versions`, `evaluation` |
| `module_access` | `bank`, `digest`, `program_id` | `state`, `checker`, `history` |
| `outbox` | `id` | `aggregate_type`, `event_type`, `topic`, `partition_key`, `payload`, `status`, `created_at`, `sent_at` |
| `policy_decision` | `event_id`, `program_id` | `member_id`, `rule_id`, `epoch`, `period`, `facts`, `result`, `state`, `evaluated_at`, `partial_request`, `delivered_partial`, `retain_until` |
| `policy_fact` | `program_id`, `customer_id`, `source`, `observed_at` | `fields`, `units`, `source_ref` |
| `returnable_grant` | `source_ref` | `event_id`, `program_id`, `benefit`, `points`, `returned`, `occurred_at`, `source_cap` |
| `shedlock` | `name` | `lock_until`, `locked_at`, `locked_by` |

## 5. `loyalty-redemption`

`redemption_idempotency` leads a retry back to its saga. `redemption_saga` retains fulfillment, recovery and bank-order evidence. Reconcile interrupted cash transfers by their original order ID. An ordinary voucher timeout and a later partner delivery are a separate review case. Reward revisions bind the quote to the approval and step-up checks.

| Table | Primary key | Other columns |
|---|---|---|
| `outbox` | `id` | `aggregate_type`, `event_type`, `topic`, `partition_key`, `payload`, `status`, `created_at`, `sent_at` |
| `redemption_audit_log` | `audit_id` | `actor_keycloak_id`, `action`, `entity_type`, `entity_id`, `before_json`, `after_json`, `occurred_at`, `prev_hash`, `row_hash` |
| `redemption_idempotency` | `idempotency_key` | `saga_id`, `created_at` |
| `redemption_saga` | `saga_id` | `program_id`, `member_id`, `reward_id`, `reward_type_code`, `point_cost`, `reservation_id`, `status`, `external_ref`, `ledger_entry_id`, `failure_reason`, `created_at`, `updated_at`, `order_id`, `customer_id`, `account_tag`, `reward_revision`, `payout_amount`, `payout_currency`, `payout_decision`, `payment_ref`, `check_count`, `next_check`, `late_delivery_at`, `payout_in_minor_units`, `drawing_params` |
| `reward` | `reward_id` | `program_id`, `reward_type_code`, `reward_revision`, `name`, `point_cost`, `status`, `fulfillment_params`, `effective_from`, `effective_to`, `created_at`, `updated_at`, `activation_request_id`, `activation_receipts` |
| `reward_eligibility` | `reward_id` | `min_tier_ordinal`, `segment`, `currency`, `per_member_cap`, `min_tenure_days`, `created_at` |
| `reward_inventory` | `reward_id` | `total`, `remaining`, `updated_at` |
| `reward_type` | `reward_type_code` | `display_name`, `fulfillment_adapter_class`, `parameter_schema`, `is_async`, `created_at` |
| `shedlock` | `name` | `lock_until`, `locked_at`, `locked_by` |
| `voucher_inbox` | `id` | `external_ref`, `issued`, `voucher_code`, `received_at`, `saga_id` |
| `voucher_workflow` | `saga_id` | `reference`, `definition_version`, `instance_id`, `outcome`, `voucher_code`, `next_attempt`, `signalled_at` |

The unique workflow reference links to the Engine business key. Keep voucher codes restricted to Redemption. A missing link on an older order can be legitimate. Reconcile the order with its original path before retrying. A null `voucher_inbox.saga_id` means the callback still needs matching. The inbox deduplicates identical evidence by partner reference, issue outcome and code, including null codes.

## 6. `loyalty-campaign`

Program-scoped campaigns own the drawing window. A drawing entry links back to a redemption. Preserve unique entry references, selection inputs and winner records when recovering a draw. The sample program code is aligned by V3.

V5 marks entries in non-open drawings `COMMITTED` to preserve historical results. These rows can lack a ledger reference. Entries in open drawings start as `PENDING` and block winner selection until reconciled. Only `COMMITTED` entries participate in selection. `CANCELLED` releases entry capacity and preserves the key against delayed submissions.

| Table | Primary key | Other columns |
|---|---|---|
| `campaign` | `campaign_id` | `program_id`, `program_code`, `name`, `status`, `starts_at`, `ends_at`, `multiplier_rule`, `target_segment`, `created_at`, `updated_at` |
| `campaign_audit_log` | `audit_id` | `actor_keycloak_id`, `action`, `entity_type`, `entity_id`, `before_json`, `after_json`, `occurred_at`, `prev_hash`, `row_hash` |
| `drawing` | `drawing_id` | `campaign_id`, `program_id`, `prize`, `entry_window_start`, `entry_window_end`, `draw_at`, `selection_strategy`, `winners_count`, `status`, `created_at`, `updated_at`, `entry_budget`, `entries_per_member` |
| `drawing_entry` | `entry_id` | `drawing_id`, `member_id`, `saga_id`, `idempotency_key`, `weight`, `created_at`, `settlement`, `ledger_entry_id` |
| `outbox` | `id` | `aggregate_type`, `event_type`, `topic`, `partition_key`, `payload`, `status`, `created_at`, `sent_at` |
| `shedlock` | `name` | `lock_until`, `locked_at`, `locked_by` |
| `winner_record` | `winner_id` | `drawing_id`, `member_id`, `winner_index`, `seed_hex`, `drawn_at` |

## 7. Integration Bridge and BFFs

Bridge validates and translates bank events, forwards reversals and publishes fraud signals. Its offsets and transient counters are separate from Core’s persisted fraud records. Mobile and Admin aggregate service responses. None of these three services owns a PostgreSQL database. The bank simulator’s SQLite journal and local settlement case file are outside the four application databases.

## 8. Cross-service logical reference map

| Key | Ownership and interpretation |
|---|---|
| Bank, identity source, external ID | Profile and Core identity mapping. Preserve the exact string, including leading zeros. |
| Program, member | Core checks membership for the selected program. Never use a CIF as a member ID. |
| Event, program, member, rule | Earning prepares grants. Core stores receipts and per-rule ledger references. The original event identifies the refund source. |
| Bank, submission key | For rule activations, compare maker, target and expected version with the original approval before retrying. |
| Program, request, workflow | Join `rule_workflow.request_id` to `approval_request.approval_request_id` within the same program and bank. Compare workflow `state` with approval `status`. The route table only governs future submissions. |
| Bank, program, module digest | `module_access` holds the program grant. Compare the package version and digest in `bank_module` with the saved `policy_decision` evidence. |
| Approval, target, revision | Core records the request. Earning or Redemption records which request activated the draft. |
| Redemption, bank order, reservation | Redemption reconciles the order. Core alone commits or releases its matching hold. |
| Campaign, drawing, entry | Match program, drawing, member, saga and idempotency key. For a new committed entry, reconcile `drawing_entry.ledger_entry_id` to the saga and the Core debit. |

## 9. Validation

Apply the scripts below in numeric version order. Compare PostgreSQL tables, columns and primary keys against this inventory. Validate upgrades with existing data. The [lab runbook](../deployments/README.md) covers the independent statement comparison, repeated reconciliation and isolated restore. It also describes exclusions such as Kafka offsets and live failover.

## 10. Flyway migrations

Bank overlays additionally use repeatable scripts to disable unchanged samples in [Redemption](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/profile/R__disable_local_rewards.sql) and [Campaign](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-campaign/src/main/resources/db/profile/R__disable_local_campaign.sql). They are separate from the 61 versioned migrations.

The links below point to the runnable source for each change. Use the checked-out revision when reproducing a release. The previous design appendix remains in Git history at `7bcbc01`. It is historical and must not be applied as a migration.

### 10.1 loyalty-core

- [V1__baseline.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V1__baseline.sql)
- [V2__seed_program.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V2__seed_program.sql)
- [V3__tcs_grace.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V3__tcs_grace.sql)
- [V4__tier_earn_multiplier.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V4__tier_earn_multiplier.sql)
- [V5__approval_actors.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V5__approval_actors.sql)
- [V6__approval_activation.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V6__approval_activation.sql)
- [V7__fraud_alert.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V7__fraud_alert.sql)
- [V8__payment_refunds.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V8__payment_refunds.sql)
- [V9__legacy_event_lookup.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V9__legacy_event_lookup.sql)
- [V10__customer_identity.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V10__customer_identity.sql)
- [V11__deployment_calendar.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V11__deployment_calendar.sql)
- [V12__deployment_program.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V12__deployment_program.sql)
- [V13__membership_history.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V13__membership_history.sql)
- [V14__program_payments.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V14__program_payments.sql)
- [V15__unallocated_events.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V15__unallocated_events.sql)
- [V16__approval_target_version.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V16__approval_target_version.sql)
- [V17__enrollment_timeout.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V17__enrollment_timeout.sql)
- [V18__recovery_policy.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V18__recovery_policy.sql)
- [V19__partial_awards.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V19__partial_awards.sql)
- [V20__fact_upgrade_approval.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V20__fact_upgrade_approval.sql)
- [V21__expiry_conversion.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V21__expiry_conversion.sql)
- [V22__reverification.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V22__reverification.sql)
- [V23__rule_submission.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V23__rule_submission.sql)
- [V24__approval_requirements.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V24__approval_requirements.sql)
- [V25__rule_workflow.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V25__rule_workflow.sql)
- [V26__reservation_cohorts.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V26__reservation_cohorts.sql)
- [V27__late_closure_review.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V27__late_closure_review.sql)
- [V28__cashback_reservation_fence.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-core/src/main/resources/db/migration/V28__cashback_reservation_fence.sql)

### 10.2 loyalty-earning

- [V1__baseline.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V1__baseline.sql)
- [V2__seed_earn_sources.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V2__seed_earn_sources.sql)
- [V3__source_aggregate_cap.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V3__source_aggregate_cap.sql)
- [V4__pending_earn_delivery.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V4__pending_earn_delivery.sql)
- [V5__earn_program_targets.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V5__earn_program_targets.sql)
- [V6__earn_resolution_recovery.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V6__earn_resolution_recovery.sql)
- [V7__activation_request.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V7__activation_request.sql)
- [V8__policy_history.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V8__policy_history.sql)
- [V9__cap_history.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V9__cap_history.sql)
- [V10__policy_cap_releases.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V10__policy_cap_releases.sql)
- [V11__fact_upgrades.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V11__fact_upgrades.sql)
- [V12__partial_delivery.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V12__partial_delivery.sql)
- [V13__decision_retention.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V13__decision_retention.sql)
- [V14__observation_units.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V14__observation_units.sql)
- [V15__bank_modules.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V15__bank_modules.sql)
- [V16__observation_reference.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-earning/src/main/resources/db/migration/V16__observation_reference.sql)

### 10.3 loyalty-redemption

- [V1__baseline.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V1__baseline.sql)
- [V2__seed_reward_types.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V2__seed_reward_types.sql)
- [V3__seed_more_reward_types.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V3__seed_more_reward_types.sql)
- [V4__cashback_orders.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V4__cashback_orders.sql)
- [V5__late_voucher.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V5__late_voucher.sql)
- [V6__cashback_units.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V6__cashback_units.sql)
- [V7__activation_request.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V7__activation_request.sql)
- [V8__reward_activation_receipts.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V8__reward_activation_receipts.sql)
- [V9__voucher_workflow.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V9__voucher_workflow.sql)
- [V10__voucher_inbox.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V10__voucher_inbox.sql)
- [V11__drawing_delivery.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V11__drawing_delivery.sql)
- [V12__retry_unreserved_cashback.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-redemption/src/main/resources/db/migration/V12__retry_unreserved_cashback.sql)

### 10.4 loyalty-campaign

- [V1__baseline.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-campaign/src/main/resources/db/migration/V1__baseline.sql)
- [V2__seed_sample.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-campaign/src/main/resources/db/migration/V2__seed_sample.sql)
- [V3__align_sample_program_code.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-campaign/src/main/resources/db/migration/V3__align_sample_program_code.sql)
- [V4__drawing_entry_limits.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-campaign/src/main/resources/db/migration/V4__drawing_entry_limits.sql)
- [V5__entry_settlement.sql](https://github.com/batnam/rochallor-loyalty/blob/main/src/loyalty-campaign/src/main/resources/db/migration/V5__entry_settlement.sql)

## Extension evidence

Core holds rule submission keys, decision requirements, routes and workflow case links. Earning holds immutable `bank_module` artifacts, `module_access` history, `policy_fact` source references and classification evidence in `policy_decision`. A rejected submission or review at Earning records the actor, Program, operation and error code in `earning_audit_log` after rollback. Reviews include the package digest. Restrict access to reviewers. Retain evidence with the original decision. See the [lab procedures](extension-lab.md).
