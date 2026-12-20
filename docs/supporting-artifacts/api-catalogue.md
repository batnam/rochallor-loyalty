# Rochallor Loyalty Platform — API Catalogue

The seven Spring services expose **139 business operations**. The reference bank adapter defines another five. Health probes, simulator controls and Kafka messages are outside this HTTP inventory. See the [operator guide](../USER-GUIDE.md) for authorization examples and the [event catalogue](event-catalogue.md) for Kafka.

| OpenAPI contract | Format | Operations | Boundary |
|---|---|---:|---|
| [loyalty-mobile-bff](../openapi/loyalty-mobile-bff.yaml) | 3.0.3 | 21 | Mobile customer |
| [loyalty-admin-bff](../openapi/loyalty-admin-bff.yaml) | 3.0.3 | 38 | Employee |
| [loyalty-integration-bridge-webhooks](../openapi/loyalty-integration-bridge-webhooks.yaml) | 3.0.3 | 1 | Voucher partner |
| [loyalty-core](../openapi/internal/loyalty-core.yaml) | 3.1.0 | 38 | Internal service |
| [loyalty-earning](../openapi/internal/loyalty-earning.yaml) | 3.1.0 | 20 | Internal service |
| [loyalty-redemption](../openapi/internal/loyalty-redemption.yaml) | 3.1.0 | 11 | Internal service |
| [loyalty-campaign](../openapi/internal/loyalty-campaign.yaml) | 3.1.0 | 10 | Internal service |
| [bank-adapter](../openapi/bank-adapter.yaml) | 3.0.3 | 5 | Bank adapter |

## 1. Authentication & authorization

- **Mobile.** With IAM configured, only the seven v2 customer routes are available. Match the bearer context to exactly one `X-Identity-Source` and `X-External-Customer-Id`. Resolve the member by program. Only the owner can poll a redemption. Protected cashback needs the verified account and `X-Step-Up-Token` bound to the quote.
- **Admin.** IAM supplies actor, roles and program grants. Omit `userId` and `roles`. A CS maker requests adjustments, a campaign manager requests draft activation and a different CS checker supplies the decision proof. Filter fraud alerts by program. The approval queue respects the caller’s scope. Global member search, member detail and reward-type listing are denied under IAM.
- **Local compatibility.** Without bank IAM, numeric customer IDs, external identity headers and employee query parameters are trusted test fixtures. Isolate this environment.
- **Voucher webhook.** Verify the timestamp and signature over the exact payload. See the [ingress contract](../asyncapi/INGRESS-CONTRACT.md).
- **Internal calls.** The four internal files use OpenAPI 3.1.0 to declare mutual TLS. Keep these APIs on a private network. The Compose lab does not provision production service certificates. Use a 3.1-capable validator or generator.

## 2. Conventions

The paths below are relative to the service base URL. Example gateway prefixes are `/api/loyalty/mobile` and `/api/loyalty/admin`. Read the selected operation for required headers, request bodies, response schemas and status codes. Preserve opaque IDs, leading zeros and the original transaction time. Use integer minor units on v2 monetary boundaries.

For a new redemption, read the eligible catalogue and confirm the quoted `rewardRevision` and `pointCost` with the customer. Send that revision with the order. HTTP 409 `QUOTE_CHANGED` requires renewed confirmation. Omission of the revision selects the initial price only.

**Redemption** returns HTTP 202 while work is pending. Reuse the `Idempotency-Key` for the same order. A lost response leaves the bank outcome unknown. Poll the original order before taking further action.

**Rule activation** also returns HTTP 202. Supply `expectedVersion` and a stable `Idempotency-Key` to `PATCH /rules/{ruleId}`. A replay can return the original case after a decision. Read the approval status. For a routed request compare `decision` with workflow `state` under `/programs/{programId}/workflows/{requestId}`. An unrouted request has no workflow.

**Extension access** requires an IAM program grant. Admin BFF passes service credentials to Core for workflows and Earning for modules. Clients use the bank identity and select a granted module from the program catalogue. See the [extension lab](extension-lab.md) for recovery and role separation.

## 3. Endpoint inventory

### 3.1 `loyalty-mobile-bff` (21 operations)

| Method | Path | Operation ID |
|---|---|---|
| `POST` | `/v2/me/programs/{programId}/opt-in` | `optInExternalCustomer` |
| `POST` | `/v2/me/programs/{programId}/opt-out` | `optOutExternalCustomer` |
| `GET` | `/v2/me/programs/{programId}/balance` | `externalCustomerBalance` |
| `GET` | `/v2/me/programs/{programId}/transactions` | `externalCustomerTransactions` |
| `GET` | `/v2/me/programs/{programId}/rewards` | `listExternalCustomerRewards` |
| `GET` | `/v2/me/programs/{programId}/redemptions/{id}` | `externalRedemptionStatus` |
| `POST` | `/v2/redemptions` | `redeemExternalCustomer` |
| `GET` | `/me/programs` | `listEnrolledPrograms` |
| `POST` | `/me/programs/{programId}/opt-in` | `optInToProgram` |
| `POST` | `/me/programs/{programId}/opt-out` | `optOutOfProgram` |
| `POST` | `/me/programs/{programId}/tcs-acceptance` | `acceptProgramTcs` |
| `GET` | `/me/programs/{programId}/balance` | `getBalance` |
| `GET` | `/me/programs/{programId}/transactions` | `listTransactions` |
| `GET` | `/me/programs/{programId}/tier` | `getTierState` |
| `GET` | `/me/programs/{programId}/expiring-points` | `listExpiringPoints` |
| `GET` | `/me/programs/{programId}/rewards` | `listRewards` |
| `GET` | `/rewards/{rewardId}` | `getReward` |
| `POST` | `/redemptions` | `redeem` |
| `GET` | `/redemptions/{redemptionId}` | `getRedemption` |
| `GET` | `/me/programs/{programId}/campaigns` | `listCampaigns` |
| `GET` | `/me/programs/{programId}/drawing-entries` | `listMyDrawingEntries` |

### 3.2 `loyalty-admin-bff` (38 operations)

| Method | Path | Operation ID |
|---|---|---|
| `PUT` | `/programs/{programId}/workflows` | `configureRuleWorkflowAdmin` |
| `GET` | `/programs/{programId}/workflows/{requestId}` | `inspectRuleWorkflowAdmin` |
| `GET` | `/programs/{programId}/modules` | `inspectModulesAdmin` |
| `POST` | `/programs/{programId}/modules` | `registerModuleAdmin` |
| `GET` | `/programs/{programId}/modules/catalog` | `listGrantedModulesAdmin` |
| `POST` | `/programs/{programId}/modules/{action}` | `reviewModuleAdmin` |
| `POST` | `/v2/members/lookup` | `lookupMembersByExternalIdentity` |
| `GET` | `/members` | `findMembers` |
| `GET` | `/members/{memberId}` | `getMember` |
| `GET` | `/members/{memberId}/programs/{programId}/ledger` | `getMemberLedger` |
| `POST` | `/approval-requests` | `createApprovalRequest` |
| `GET` | `/approval-requests` | `listApprovalRequests` |
| `POST` | `/approval-requests/{requestId}/confirm` | `confirmApprovalRequest` |
| `GET` | `/programs/{programId}/earn-sources` | `listEarnSources` |
| `GET` | `/programs/{programId}/rules` | `listRules` |
| `POST` | `/programs/{programId}/rules` | `createRule` |
| `POST` | `/programs/{programId}/rules/{ruleId}/dry-run` | `dryRunRule` |
| `PATCH` | `/rules/{ruleId}` | `updateRuleStatus` |
| `GET` | `/reward-types` | `listRewardTypes` |
| `GET` | `/programs/{programId}/rewards` | `listRewardsAdmin` |
| `POST` | `/programs/{programId}/rewards` | `createReward` |
| `PATCH` | `/rewards/{rewardId}` | `updateRewardStatus` |
| `GET` | `/programs/{programId}/campaigns` | `listCampaignsAdmin` |
| `POST` | `/programs/{programId}/campaigns` | `createCampaign` |
| `PATCH` | `/campaigns/{campaignId}` | `updateCampaignStatus` |
| `POST` | `/campaigns/{campaignId}/drawings` | `createDrawing` |
| `GET` | `/drawings/{drawingId}/winners` | `listDrawingWinners` |
| `GET` | `/fraud/alerts` | `listFraudAlerts` |
| `POST` | `/programs/{programId}/expiry-conversions` | `proposeExpiryConversion` |
| `GET` | `/programs/{programId}/expiry-conversions/{id}` | `getExpiryConversion` |
| `GET` | `/programs/{programId}/policies/pending` | `getPolicyQueue` |
| `GET` | `/programs/{programId}/policies/limit-changes` | `listPolicyLimitChanges` |
| `GET` | `/programs/{programId}/policies/dependencies` | `listFactDependencies` |
| `POST` | `/programs/{programId}/policies/upgrades` | `proposeFactUpgrade` |
| `GET` | `/programs/{programId}/policies/upgrades/{id}` | `getFactUpgrade` |
| `POST` | `/programs/{programId}/policies/upgrades/{id}/submit` | `submitFactUpgrade` |
| `POST` | `/programs/{programId}/policies/simulate` | `simulatePolicy` |
| `GET` | `/programs/{programId}/policies/decisions` | `getPolicyDecision` |

### 3.3 `loyalty-integration-bridge-webhooks` (1 operation)

| Method | Path | Operation ID |
|---|---|---|
| `POST` | `/webhooks/voucher` | `receiveVoucherCallback` |

### 3.4 `loyalty-core` (38 operations)

| Method | Path | Operation ID |
|---|---|---|
| `PUT` | `/programs/{programId}/workflows` | `configureRuleWorkflowCore` |
| `GET` | `/programs/{programId}/workflows/{requestId}` | `inspectRuleWorkflowCore` |
| `GET` | `/members` | `findMembers` |
| `POST` | `/members` | `enrolMember` |
| `GET` | `/members/programs` | `getCustomerPrograms` |
| `GET` | `/members/{memberId}` | `getMemberDetail` |
| `POST` | `/members/{memberId}/opt-out` | `optOutMember` |
| `POST` | `/members/{memberId}/tcs-acceptance` | `acceptMemberTerms` |
| `GET` | `/approval-requests` | `findCoreApprovals` |
| `POST` | `/approval-requests` | `requestCoreApproval` |
| `GET` | `/approval-requests/{id}` | `getCoreApproval` |
| `POST` | `/approval-requests/{id}/confirm` | `confirmCoreApproval` |
| `POST` | `/approval-requests/{id}/reject` | `rejectCoreApproval` |
| `POST` | `/v2/customer-identities` | `registerCustomerIdentity` |
| `POST` | `/v2/customer-identities/lookup` | `lookupCustomerIdentity` |
| `GET` | `/v2/customer-identities/{customerId}` | `reverseCustomerIdentity` |
| `POST` | `/ledger/earn-events/no-targets` | `postNoEarnTargets` |
| `POST` | `/ledger/earn-events` | `postEarnEvent` |
| `GET` | `/reconciliation/refunds` | `refundCases` |
| `POST` | `/ledger/earn` | `postLedgerEarn` |
| `POST` | `/reservations` | `createReservation` |
| `GET` | `/reservations/cashback/{orderId}` | `getCashbackHold` |
| `POST` | `/reservations/cashback` | `reserveCashback` |
| `POST` | `/reservations/{reservationId}/commit` | `commitReservation` |
| `POST` | `/reservations/{reservationId}/release` | `releaseReservation` |
| `GET` | `/members/earn-targets` | `activeEarnTargets` |
| `GET` | `/members/lookup` | `lookupMember` |
| `GET` | `/members/{memberId}/programs/{programId}/ledger` | `listMemberLedger` |
| `GET` | `/members/{memberId}/programs/{programId}/expiring-points` | `listExpiringCohorts` |
| `GET` | `/fraud/alerts` | `listFraudAlerts` |
| `GET` | `/members/{memberId}/programs/{programId}/projection` | `getMemberProjection` |
| `POST` | `/programs/{programId}/expiry-conversions` | `proposeExpiryConversion` |
| `GET` | `/programs/{programId}/expiry-conversions/{id}` | `getExpiryConversion` |
| `POST` | `/programs/{programId}/expiry-conversions/{id}/notice` | `confirmExpiryNotice` |
| `POST` | `/members/reverification` | `reverifyClosedCustomer` |
| `GET` | `/members/enrollment` | `enrollmentWindow` |
| `POST` | `/ledger/earn-events/close-enrollment` | `closeEnrollment` |
| `GET` | `/reconciliation/recovery-shortfalls` | `listRecoveryShortfalls` |

### 3.5 `loyalty-earning` (20 operations)

| Method | Path | Operation ID |
|---|---|---|
| `GET` | `/programs/{programId}/modules` | `inspectModulesEarning` |
| `POST` | `/programs/{programId}/modules` | `registerModuleEarning` |
| `GET` | `/programs/{programId}/modules/catalog` | `listGrantedModulesEarning` |
| `POST` | `/programs/{programId}/modules/{action}` | `reviewModuleEarning` |
| `GET` | `/programs/{programId}/earn-sources` | `listEarnSources` |
| `GET` | `/programs/{programId}/rules` | `listRules` |
| `POST` | `/programs/{programId}/rules` | `createRule` |
| `POST` | `/programs/{programId}/rules/{ruleId}/dry-run` | `dryRunRule` |
| `GET` | `/rules/{ruleId}` | `getRule` |
| `PATCH` | `/rules/{ruleId}` | `updateRuleStatus` |
| `GET` | `/programs/{programId}/policies/pending` | `getPolicyQueue` |
| `GET` | `/programs/{programId}/policies/limit-changes` | `listPolicyLimitChanges` |
| `GET` | `/programs/{programId}/policies/dependencies` | `listFactDependencies` |
| `POST` | `/programs/{programId}/policies/upgrades` | `proposeFactUpgrade` |
| `GET` | `/programs/{programId}/policies/upgrades/{id}` | `getFactUpgrade` |
| `GET` | `/fact-upgrades/{id}` | `resolveUpgradeTarget` |
| `PATCH` | `/fact-upgrades/{id}` | `applyFactUpgrade` |
| `POST` | `/programs/{programId}/policies/simulate` | `simulatePolicy` |
| `GET` | `/programs/{programId}/policies/decisions` | `getPolicyDecision` |
| `POST` | `/programs/{programId}/policies/facts/{source}` | `recordPolicyObservation` |

### 3.6 `loyalty-redemption` (11 operations)

| Method | Path | Operation ID |
|---|---|---|
| `POST` | `/reconciliation/vouchers/{id}/lookup` | `reconcileVoucher` |
| `GET` | `/reconciliation/vouchers` | `lateVouchers` |
| `GET` | `/reconciliation/cashback` | `outstandingCashback` |
| `POST` | `/redemptions` | `submitRedemption` |
| `GET` | `/redemptions/{redemptionId}` | `getRedemption` |
| `GET` | `/reward-types` | `listRewardTypes` |
| `GET` | `/programs/{programId}/rewards` | `listRewards` |
| `POST` | `/programs/{programId}/rewards` | `createReward` |
| `GET` | `/programs/{programId}/rewards/eligible` | `listEligibleRewards` |
| `GET` | `/rewards/{rewardId}` | `getReward` |
| `PATCH` | `/rewards/{rewardId}` | `updateReward` |

### 3.7 `loyalty-campaign` (10 operations)

| Method | Path | Operation ID |
|---|---|---|
| `GET` | `/programs/{programId}/campaigns` | `listCampaigns` |
| `POST` | `/programs/{programId}/campaigns` | `createCampaign` |
| `GET` | `/campaigns/{campaignId}` | `getCampaign` |
| `PATCH` | `/campaigns/{campaignId}` | `updateCampaignStatus` |
| `GET` | `/campaigns/{campaignId}/drawings` | `listDrawingsForCampaign` |
| `POST` | `/campaigns/{campaignId}/drawings` | `createDrawing` |
| `GET` | `/drawings/{drawingId}` | `getDrawing` |
| `POST` | `/drawings/{drawingId}/entries` | `recordDrawingEntry` |
| `GET` | `/members/{memberId}/programs/{programId}/drawing-entries` | `listMemberDrawingEntries` |
| `GET` | `/drawings/{drawingId}/winners` | `listDrawingWinners` |

### 3.8 `bank-adapter` (5 operations)

| Method | Path | Operation ID |
|---|---|---|
| `GET` | `/capabilities` | `listCapabilities` |
| `POST` | `/map/card` | `mapCard` |
| `POST` | `/disbursements` | `submitLegacyPayout` |
| `POST` | `/v2/disbursements` | `submitPayout` |
| `GET` | `/disbursements/{orderId}` | `lookupPayout` |

## 4. Reconciliation & design notes

- [Policy Studio and DSL v2](../dsl/business-policies.md) support program-scoped simulation, dependency review, staged release and inspection of waiting decisions. Trusted connector and notice routes stay internal.
- Core accepts an append-only sequence of partial grants followed by a final batch per event and target program through `POST /ledger/earn-events` and a separate no-target receipt. The legacy single-grant endpoint supports compatibility. Retry the original evaluation and keep its receipts.
- Activate a draft rule or reward through Admin PATCH. The resulting approval can enter `APPLYING` if contact with the owner is interrupted. Recover using the original checker and bank proof. The public `approval-<id>` reference cannot authorize a decision.
- A bank lookup, activation receipt and approval proof serve different purposes. Never reuse one as another. Operations should inspect unresolved cashback separately from late voucher fulfillment.

## 5. Validation

Compare each method and route to its Spring controller, treating template names as parameters. Check unique operation IDs within each file, YAML keys and local references. Validate all eight contracts and run the [SDK contract suite](https://github.com/batnam/rochallor-loyalty/tree/main/sdk/contract-test-kit). Route coverage alone cannot verify payload or authorization behavior. Exercise those using the [bank labs](../deployments/README.md).
