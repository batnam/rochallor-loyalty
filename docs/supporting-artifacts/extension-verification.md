# Bank Module SDK and workflow engine verification

This historical report predates the packaged Engine deployment. The hashes and counts below describe that experiment. Current deployments use the [GHCR Engine image and Java worker SDK](../guides/workflow-engine.md) and include a separate voucher workflow.

**Decision on 19 December 2026** — Continue with synthetic data in the lab. Live traffic and bank acceptance remain pending. This run covered one card classifier, one Observation source and one rule activation workflow. See [Lab setup and shutdown](extension-lab.md).

## Test scope

- The comparison baseline was `ad7d5c6`. Each of the two workstreams had 12 tickets. The build identifiers below apply to this historical run.
- Chrome and Playwright exercised the embedded Bank Employee Portal (BEP) with two employee sessions, lab IAM and a simulated host page. The tests used running Admin BFF, Earning, Core, Kafka and PostgreSQL services.
- Rochallor Engine `f4f19de` ran on Linux ARM64 over REST. Versions 1 and 2 of `loyalty-rule` used WAIT. Version 3 added an interrupting timer. The alternative BPM provider ran in memory. The tests excluded gRPC, workers, lease loss, USER_TASK, a live bank BPM and external mTLS.
- The team packaged SDK 0.1.0, extracted it and built the samples in a clean environment. Independent validation by a bank engineering team remains open.
- Each profile used separate synthetic transactions in its own currency. With six concurrent submissions per measurement, the nearest-rank p95 is the highest observation. Use these results for regression checks. Capacity and service cost still need representative workloads.

The team ran `extension_cases.py` in sequence in a dedicated Docker project for each profile. OFF and OBSERVE used equivalent purchases and business conditions. OBSERVE succeeded the rule activated in OFF, used fresh IDs and checked incremental balance changes. A used one Program. B and C also tested switching Programs, late responses and attempts to save drafts outside the employee's scope.

## Measurements

The 12 runs submitted 72 requests, six at a time. The test thresholds were a submission p95 under 5,000 ms, credit within 20,000 ms and reconciliation within 30,000 ms. OFF supplied the baseline. In the other modes the team tested earning while the coordinator was disconnected. Reconciliation time runs from restoring connectivity until all six decisions have been processed. All 12 runs reconciled.

| Profile | Mode | Coordinator | Submission p95 (ms) | Credit (ms) | Reconciliation (ms) |
|---|---|---|---:|---:|---:|
| A | OFF | — | 144 | 1103 | 288 |
| A | OBSERVE | Rochallor | 89 | 1052 | 1309 |
| A | COORDINATE | Rochallor | 84 | 1036 | 1322 |
| A | COORDINATE | Simulated BPM | 118 | 1066 | 1370 |
| B | OFF | — | 92 | 1049 | 224 |
| B | OBSERVE | Rochallor | 82 | 1059 | 1317 |
| B | COORDINATE | Rochallor | 138 | 1054 | 1414 |
| B | COORDINATE | Simulated BPM | 95 | 1085 | 1343 |
| C | OFF | — | 393 | 1281 | 1052 |
| C | OBSERVE | Rochallor | 122 | 1059 | 1317 |
| C | COORDINATE | Rochallor | 126 | 1079 | 1353 |
| C | COORDINATE | Simulated BPM | 88 | 1066 | 1406 |

Module execution limits were 500 ms and 10,000 fuel units. The retry column records one successful classification after a failure. WF-T10 measures the time from clearing a connection fault until Core recovered the existing workflow and reconciled the decision during restart.

| Profile | Program | BEP submission OFF / OBSERVE (ms) | WF-T10 recovery (ms) | Module retry (ms) | Fuel used | Held for review |
|---|---:|---:|---:|---:|---:|---:|
| A | 1 | 183 / 69 | 3054 | 17 | 6 | 1 |
| B | 3 | 152 / 69 | 2044 | 1 | 6 | 1 |
| C | 2 | 639 / 244 | 3085 | 1 | 6 | 1 |

## Regression results on the same service build

| Suite | Result |
|---|---|
| Java | 369 passed across seven services. Core 115, Earning 94, Admin BFF 16, Mobile BFF 12, Redemption 70, Campaign 37 and Integration Bridge 25. |
| Tooling | 13 contract, 15 deployment and 7 simulator checks passed. |
| Bank Integration SDK 1.0.0 | 68 passed and 16 skipped according to declared capabilities. A 27/28, B 20/28 and C 21/28. |
| Bank Module SDK 0.1.0 | 3 passed. Both examples built and ran in a fresh Python 3.12 environment. The sample digest matched the package used in B's BEP. |
| Extension E2E | 108 passed, 36 per profile. Chrome was required. No cases were skipped in this suite. WF-T08 was outside the run. |
| Default E2E | 60 passed. Two reconciliation runs agreed and found no differences. |
| Restore | Backup took 0.437 seconds. Restore and reconciliation took 3.327 seconds. Four databases were covered. ShedLock, Kafka offsets and live cutover were excluded. |
| Profiles and adapters | 6 passed on the same seven images. |
| Multiple Programs | 12 passed across A, B and C. A purchase made before enrollment earned zero even when delivered later. |
| Authorization, IAM and BEP | 15 passed across A, B and C. All three used Chrome. |
| B load drill | 1 passed. Two workers processed 212 events with 318 grants across P1 and P2. Reconciliation found no differences. |

The default suite deliberately raised alerts for overdue reservations, cashback review, late vouchers and blocked decisions. Ledger reconciliation found no discrepancy.

Six journey and access reports passed reconciliation before the lab manifest was created. The extension suite has its own reports. Concurrent runs of the C controls and C extensions initially competed for a port. The team stopped the temporary environment and reran the entire controls suite once the port was free.

B sent 100 events at 100/s, then 100 at 500/s and stopped one worker during the burst. The respective p95 latencies were 3.622 and 3.898 seconds. The Kafka restart case had 10 acknowledged events and a p95 of 17.669 seconds. This separate regression drill used two customers, two workers and a different dataset. The module and approval paths still need testing at 500/s.

The team verified the recorded hashes of 11 manifest files and 85 migration, contract and schema files. Checks covered 53 versioned migrations, the primary keys and column order of 62 application tables, and eight OpenAPI contracts. The API catalogue matched 139 operations across the seven services. The adapter has five additional operations.

### Build identifiers

- Service code `543bd4ae4415ee11be091499966a46da703c63a7`. Commits `593e542` and `1a708db` added Java tests only.
- Rochallor Engine SHA-256 `69eec7a77beb7e2aa966f1c3e6c884098527353ef784a99e44c33da0adfeeeab`.
- Bank Module SDK 0.1.0 SHA-256 `017d3d6997539ab50d3624c08df9ddf00e271c6c8875fa729a5801b2097a83bc`.

| Image | SHA-256 |
|---|---|
| loyalty-admin-bff | `3adefe00ec11426192a5a24423747f544940627a0bad6ef668ae61730d51b8a9` |
| loyalty-campaign | `6a06872c30c19eba16954c352002b22f7d0746a5afd6ea3781bdf6fc095004ea` |
| loyalty-core | `336eb7be6b316331294e97a8acee337fa87ca56a80ff5d6a0dd203448ff1ec93` |
| loyalty-earning | `474a4f0708042ac4f719f1d01e193ad6bb94884b17ef986fd208846b35be2443` |
| loyalty-integration-bridge | `9bd08086c61c5cecbf706f8448e01b22e2478dfc5676669946e862c1fa2260eb` |
| loyalty-mobile-bff | `b111df98d4309930675687851a71227d3b25a70cf8a6bedfd22612ea80f2b982` |
| loyalty-redemption | `8dab3c3643c403c9bd09f3a5fdc15f8c47e1463d71798b18a1682b4cd669a875` |
| module-runner A | `7f514b0cec0cf6f728291f95e5060006f4b481865e13cb456cec243d83539da0` |
| module-runner B | `b6a83305ab9b58c77f198da4b748b54d12fe1fd5333d12f7fdb4b189aec9d144` |
| module-runner C | `3c4cec5a8742962ea3d8b5b71ff2fcf685da3b84ce1facf23b02209b64e44f50` |

The seven service images stayed fixed. Each profile built its runner separately. All three runner images had the same filesystem layers.

## Module cases

| Case | Tickets | Lab evidence |
|---|---|---|
| MOD-BEP-01 | 01, 06 | On P1, package v1 returned 23 points for LOCAL and 0 for OTHER. B and C also received a late P1 response after switching to P2. A has one Program. |
| MOD-T01 | 02, 04, 05 | **Technical checks passed. Independent acceptance pending.** The packaged SDK checked the function signature, limits, permissions and outputs. The team submitted that exact package to the running service. |
| MOD-T02 | 05, 06 | Concurrent submission, retry and rejection of changed content under the same ID and version. The record identified submitter, checker and grant administrator. |
| MOD-T03 | 06, 07 | Self-approval and incorrect roles were blocked. Package approval, grants and rule approval were separate. The test checked enrollment at purchase, zero awards and replay. |
| MOD-T04 | 01, 02, 06, 10 | Changed actor, Program, bank and read permissions. P2 rejected a direct P1 reference. Successful classifications in runner logs did not increase after revocation. |
| MOD-T05 | 08 | Compared two versions with the same simulated capacity. Submitted exactly at the v2 boundary, then one microsecond before it as a late arrival, then after it. Grants of 23, 23 and 4 exhausted the 50-point cap and stayed unchanged on replay. |
| MOD-T06 | 02, 03, 09 | Tested wrong types, scope and units, missing references, stale and future evidence. Recovered a sample exactly 60 seconds old. During runner downtime an independent group earned 2 points. Recovery added 11. |
| MOD-T07 | 10, 11 | Retrieved decisions worth 7 and 0 in the BEP after revocation and runner shutdown. Checked request IDs and versions. A separate Observation case checked source evidence. |
| MOD-T08 | 08, 10, 12 | Retirement blocked drafts and release. The team revoked access during a pending case, restarted Earning, approved a successor using v1 and earned 9 points on a new purchase. |

**Reconciliation after revocation** — The last case deliberately left one transaction for review on each P1. The expected finding is `unresolved earn source`. Check the version-specific queue, completed grants, receipt count and both balances separately. Preserve the open case. Never issue a compensating award merely to clear a report. Stop expansion on any other discrepancy.

## Workflow cases

| Case | Tickets | Lab evidence |
|---|---|---|
| WF-BEP-01 | 01, 06 | Separate BEP sessions submitted and confirmed a request. OFF and OBSERVE each earned 17 points. Each run checked the receipt ID. |
| WF-T01 | 01, 03, 06 | Self-approval, read-only access, wrong Program, expiry, stale revision, rejection and valid approval. |
| WF-T02 | 02, 04, 05 | Parallel submission, lost BEP response, key reuse after reload, HTTP 409, lost instance-creation response and recovery of completed instances. |
| WF-T03 | 06, 07 | Response before WAIT, wrong step, duplicates, 404/409/503 before signal acceptance, lost responses after acceptance, timer interruption and a cancellation race. Core retained decision authority. |
| WF-T04 | 08 | Dropped the PATCH response after Earning applied the change, restarted Core, tested incorrect proof and reconfirmed the original decision. A mismatched receipt required review. |
| WF-T05 | 03, 04 | Changed the definition version between requests, archived a draft and attempted two approval levels in the single-level lab. |
| WF-T06 | 04, 09, 10 | Lost connectivity in observation and coordination modes. The original request remained open, overdue work raised an alert and active rules continued earning. |
| WF-T07 | 01, 05, 11 | Reused IDs in separate deployments, checked employee access and service keys, and searched logs and reports for known lab credentials and identity samples. Independent security review remains open. |
| WF-T08 | 12 | **Deferred by specification.** The cashback exception contract awaits approval. The design calls for lookup by the same Bank order ID for duplicate, late or uncertain callbacks. A timeout alone cannot justify a new order or release of the reservation. |
| WF-T09 | 09, 11 | Switched from simulated BPM to Rochallor. Existing cases retained their coordinator. New cases followed the new route. |
| WF-T10 | 05, 07, 10, 12 | Paused intake and staggered restarts on both sides. Checked original keys, history and outcomes before reopening. |

## Follow-up checks

- A second simulation response hid a legitimate HTTP 403 after a save. Commit `5d17267` disabled save and simulation during the request. Chrome delayed the response, verified the controls were disabled and checked the displayed 403. Four runs passed on the new image.
- Earning previously rejected self-approval with 403 without an audit record. Commit `543bd4a` recorded a reason code after rollback. The test found `SUBMITTED` and exactly one `ModuleBlocked` record with the right digest and no caller-supplied note.
- The Core relay contract test at `593e542` exercised a PAUSED route with a missing key. Its HTTP fixture supplied an empty result page, wrong version, multiple results, wrong wait attempt and wrong step type. The relay neither recreated an instance nor sent a signal.
- The Earning test at `1a708db` checked stricter source permissions and module identity after a block. It preserved the settled classification for lookup and prevented reuse for a new award.

## Acceptance limits

- Among 24 tickets, SDK ticket 04 (MOD-T01) still needs an independent team to validate the kit. The implementer reran it from a clean archive. Ticket checkmarks cover lab results only.
- Workflow ticket 12 recorded the deferral of WF-T08. The cashback exception case has yet to be implemented or run.
- Separate cases verified the read-only Observation interface and a zero-point outcome after revocation. Live bank data, a shared multi-tenant runner and transfer of active cases between BPM providers remain outside the evidence.

## Conditions for expanding the trial

| Scope | Decision | Responsible parties |
|---|---|---|
| A/P1, B/P1, C/P1 | Continue in the lab, isolate v2 during drills and keep OFF elsewhere. Resolve open cases before requesting expansion. | Loyalty and Operations prepare evidence. Program owners, security and bank QA approve. |
| B/P2, B/P3, C/P2 | Keep current settings. Each Program needs independent business acceptance in addition to authorization tests. | Each Program owner approves scope and data sources. |
| Bank BPM, workers, payment exceptions | Defer until contracts and incident procedures are approved. | Bank integration, payments operations and risk control. |

Trial one Program at a time. Verify code provenance, resource bounds, service authentication, history retention, representative load and named approvers. Compare OFF, OBSERVE and COORDINATE in order. On scope errors, broken links or ledger discrepancies, pause new intake, preserve routing for existing cases and reconcile before retrying. No rollout beyond the lab has been approved.

## Standards

The review covered `ad7d5c6` through `6f46452`. Commit `a02673d` addressed six contract defects and two design comments.

1. `RuleWorkflows.enqueue` previously bypassed a saved route when a key disappeared. It now checks PAUSED and COORDINATE even without the key.
2. `PolicyEvaluator` could restore an Observation without a reference after access tightened. The reviewed implementation of `PolicyFacts.restore` rechecked scope, type, unit and reference requirements.
3. `BankModules.populate` could overwrite a saved classification on revocation. It retained the original group, reason and cost and separated the blocking cause into `blockedReason`.
4. A read-only `DryRunService` transaction prevented PostgreSQL from taking a shared lock on module access. The fix changed the transaction boundary and tested both simulation paths.
5. `_module` conflicted with a valid fact name. The internal `_module.evidence` key falls outside the fact name grammar.
6. The Admin BFF, Core and Earning OpenAPI contracts now allow null extension fields on earlier records.
7. Two WAIT checks now share `atWait` to verify step type, execution ID and attempt.
8. Removed a simulation boolean argument that was always false.

**Eight findings.** The greatest risk was bypassing a paused route after losing the key.

## Spec

1. Core now matches the rule, Program and request ID in Earning's PATCH receipt before marking APPLIED. Incorrect receipts enter REVIEW.
2. Core administration, Rochallor, BPM and simulator credentials were separated and tested across services.
3. Studio retains the unanswered submission UUID across reloads in the same tab, scoped by Program, rule and version. The test dropped the response after persistence.
4. A timer definition and two concurrent commands exercised signals after a timer and a cancellation race on the running engine.
5. The module block reason is stored separately from the settled classification after revocation.
6. The simulation path by rule ID now checks permissions with a corrected transaction boundary. A read-only user exercised the path.

**Six findings.** Prematurely marking APPLIED before checking the receipt was the greatest risk. The evidence and simulation findings also appear under Standards.
