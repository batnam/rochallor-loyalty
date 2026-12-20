# Rochallor Loyalty Platform — Customer Journey Maps

These maps combine the proposed bank app experience with the [Mobile API](api-catalogue.md). Protected Mobile supports seven v2 operations across opt-in, opt-out, balance, transactions, eligible rewards, redemption and order status. Dedicated tier and drawing screens use compatibility routes and need bank integration for protected access.

Bank profiles evaluate membership at `occurredAt`. A purchase before enrollment normally earns zero. A bank-approved lookback policy can allow an exception. For a missing award, ask operations to check the saved program decision and receipt.


> **Artifact §10.4** of [`enterprise-architect.md`](../enterprise-architect.md#104-supporting-artifacts).
> Detailed maps for the four member-critical journeys — **Earn, Redeem, Tier Up, Sweepstakes Win** — expanding the single overview in [§3.3](../enterprise-architect.md#33-customer-journey-map-persona-retail-loyalty-member). Each map ties the *frontstage* (what the member does/feels) to the *backstage* (the §4.6 flows, the events in [`event-catalogue.md`](event-catalogue.md), and the endpoints in [`api-catalogue.md`](api-catalogue.md)).

---

## 1. Personas

**Primary — Sophea, 32, Phnom Penh.** Salaried professional, daily card user, banks entirely on mobile. Values *effortless* rewards on spending she already does; mildly loss-averse about points expiring. Mental model: "points = a small cashback I shouldn't have to think about."

**Secondary personas (same maps, different emphasis):**
- **Dara, 45, saver** — low card spend, high balances; earns mostly via `BALANCE_THRESHOLD` / `TERM_DEPOSIT_OPENED`. Cares about tier status more than cashback.
- **Lin, 26, deal-seeker** — chases campaigns and sweepstakes; high redemption frequency; sensitive to fairness and "did I win?".

Loyalty is a **tier-2** experience (P9): it must *delight when up* and *never block banking when down*. The zero-fee positioning means loyalty is the bank's primary customer-economic differentiator — these journeys are the product, not a side feature.

---

## 2. Legend

Each journey is a table of **stages** (columns) × **lanes** (rows): **Doing** · **Touchpoint** · **Thinking & Feeling** (emotion arc 😀 delighted / 🙂 satisfied / 😐 neutral / 😟 anxious / 😡 frustrated) · **Backstage** (systems & events) · **Pain points** · **Opportunities**. "Moments that matter" call out the make-or-break interactions.


```mermaid
stateDiagram-v2
    [*] --> Discover
    Discover --> OptIn : Join + accept T&Cs<br/>(welcome bonus)
    OptIn --> Earn
    state "EARN  (J1)" as Earn
    state "TRACK / TIER UP  (J3)" as Tier
    state "REDEEM  (J2)" as Redeem
    state "SWEEPSTAKES  (J4)" as Sweep
    Earn --> Tier : qualifying balance grows
    Tier --> Redeem : spends redeemable balance
    Redeem --> Sweep : entry = a redemption
    Sweep --> Earn : re-engage
    Tier --> Earn : keep spending
    Redeem --> Earn : redeeming does NOT drop tier
    Earn --> Expiry : cohort ages
    state "POINTS EXPIRING" as Expiry
    Expiry --> Earn : 30/60-day nudge re-engages
    note right of Redeem
    Redeem never lowers Tier — the
    delight moment that keeps members
    spending their points.
    end note
```

---

## 3. Journey 1 — Earn (card spend)

**Goal:** be rewarded for normal spending, with zero effort. **SLA:** points credited p95 < 10s after the card event (§4.6.1).

| Stage | 1. Spend | 2. Settle | 3. Credit | 4. Notice | 5. Check |
|---|---|---|---|---|---|
| **Doing** | Taps card / pays online | (nothing — lives her life) | (nothing) | Sees a push: "You earned 180 points!" | Opens loyalty screen to see balance |
| **Touchpoint** | Merchant POS / online | — | — | Push notification | Mobile App loyalty tab |
| **Thinking & Feeling** | 😐 "just paying" | 😐 | 😐 | 🙂 "oh nice, that was automatic" | 😀 "balance went up, and I can see why" |
| **Backstage** | Bank transaction time | Adapter sends v1 or v2 ingress | Bridge → Earning → Core batch per program | Post only awarded events | Verify the scoped balance |
| **Pain points** | Purchase before joining | Delivery delay | Zero award or partial cap | Excessive notifications | Wrong program selected |
| **Opportunities** | Show enrollment time | Explain bank posting delay | Explain eligibility using transaction time | Group messages | Show program and date |

**Moments that matter:** (1) the **first** earn after opt-in — proves the welcome promise; (2) the push that explains *why* points arrived (transaction-linked). **Anti-pattern:** notifying on every micro-swipe — throttle/batch (R7).

**KPIs:** earn-credit p95/p99 (10s/30s); % earns notified; opt-in→first-earn time; earn-consumer lag.

---

## 4. Journey 2 — Redeem

Read the eligible catalogue at `GET /v2/me/programs/{programId}/rewards`. Show the quoted cost and submit the accepted `rewardRevision`. On `QUOTE_CHANGED` refresh and reconfirm. When the order is pending, show its existing reference and poll its status. Operations checks the protected hold and independent bank statement if the outcome stays unknown.

**Goal:** turn points into real value, confidently. **SLA:** sync reserve+commit p95 < 1.5s (§4.6.2). Two-phase reservation makes the balance feel responsive while keeping the ledger clean.

| Stage | 1. Browse | 2. Choose | 3. Confirm | 4a. Sync fulfil | 4b. Async fulfil | 5. Enjoy |
|---|---|---|---|---|---|---|
| **Doing** | Selects reward | Checks account, points and cash value | Authorizes protected cashback | Receives a final decision | Sees processing status | Checks bank credit or voucher |
| **Touchpoint** | Mobile rewards list | Reward detail | tx-PIN step-up dialog | Success screen | Pending screen + later push | CASA / voucher push |
| **Thinking & Feeling** | 🙂 "what can I get?" | 😟 "will it actually work?" | 😐 "extra step, but I get it — it's money" | 😀 "instant!" | 😐 "hope it comes through" | 😀 "it worked" |
| **Backstage** | Bank app selects an enabled offer | Bind revision and account | Verify ownership and proof | 200 terminal response | 202 and scoped polling | Verify outcome before settlement |
| **Pain points** | ineligible rewards shown then rejected | unclear point cost vs balance | step-up friction / forgotten PIN | — | "stuck processing" anxiety; partner outage | negative balance after a refund clawback feels punitive |
| **Opportunities** | Show effective balance | Preview the quote | Explain authorization | Show a receipt | Keep order ID accessible | Offer a case reference |

**When the outcome is uncertain**, display “We’re checking your payment. Your points are reserved.” Keep polling the same order. Do not invite a second purchase or promise automatic release after a timer. A confirmed decline can restore the balance. A late voucher needs separate review.

**Retry behavior.** Use the same idempotency key and order facts. Changing the target account, program or quote requires fresh authorization.

**KPIs:** redeem success rate; sync commit p95; async completion time + failure/refund rate; step-up abandonment; catalogue→redeem conversion.

---

## 5. Journey 3 — Tier Up

**Goal:** reach a higher tier and feel recognised. The mechanic that makes tier a *retention lever*: the **qualifying** balance drives tier and is **not** spent by redemption — only by expiry/reversal.

| Stage | 1. Aware | 2. Progress | 3. Approach | 4. Cross | 5. Enjoy |
|---|---|---|---|---|---|
| **Doing** | Sees "Silver — 600 pts to Gold" | Keeps spending as normal | Sees progress bar near full | Gets "You're now Gold!" push | Notices a Gold-only reward / higher multiplier |
| **Touchpoint** | Loyalty tab tier card | (background) | Progress bar | Push + in-app celebration | Rewards list + bigger earns |
| **Thinking & Feeling** | 🙂 "I'm close-ish" | 😐 | 😀 "almost there" | 😀 "made it!" | 😀 "this is worth staying for" |
| **Backstage** | Local tier route shows progress | Qualifying entries feed the projection | — | Core evaluates thresholds and any grace period | Verify reward eligibility for the current tier. Dedicated tier notifications remain proposed. |
| **Pain points** | opaque "how do I level up?" | confusion: "I redeemed, will I drop?" | unclear what counts toward tier | downgrade anxiety | benefits not obvious post-upgrade |
| **Opportunities** | explain qualifying vs redeemable simply (progress bar, not raw number) | **reassure: spending points won't cost you your tier** | "spend X more on dining for 3× to reach Gold faster" | celebratory moment + concrete new benefits | spotlight newly-unlocked rewards and the higher multiplier |

**Moments that matter:** (1) the **reassurance** that redeeming won't drop tier — the single most important message in the whole product economics; (2) the **upgrade celebration** with *concrete* unlocked value, not just a badge.

**Nuance to message carefully:** under the v1 default `ROLLING_12_MONTHS` qualifying metric, old cohorts ageing out can *lower* qualifying over time even without redemption; under `LIFETIME`, expiry can drop tier — BEP must surface this when choosing `LIFETIME`. Downgrades are now a **designed** state: a metric-derived nightly re-evaluation can lower tier, optionally after a per-Tier **grace window**. During grace, `loyalty.member.tier_at_risk.v1` drives a "spend X by DATE to keep Gold" nudge (and the mobile tier card surfaces `graceEndsAt`/`shortfall`); an actual drop emits `loyalty.member.tier_changed.v1` (`direction: DOWN`). The entry tier never drops.

**KPIs:** tier-up rate; time-in-tier; redemption rate by tier (proves redeeming doesn't suppress engagement); % members who understand qualifying vs redeemable (survey).

---

## 6. Journey 4 — Sweepstakes Win

**Goal:** the thrill of a chance to win; fairness is the trust anchor. Entry is itself a redemption (§4.6.5) — no separate entry API.

| Stage | 1. Discover | 2. Enter | 3. Wait | 4a. Win | 4b. No win |
|---|---|---|---|---|---|
| **Doing** | Sees campaign banner | Taps "Enter (1,000 pts)" | (lives her life) | Gets "🎉 You won!" push | Gets gentle "not this time" (optional) |
| **Touchpoint** | Campaign card | Reward-style confirm | — | Winner push + prize | Optional consolation push |
| **Thinking & Feeling** | 🙂 "ooh, a prize" | 🙂 "worth a shot" | 😐 "did I win?" | 😀 "I won!" | 😟→🙂 "oh well — was it fair?" |
| **Backstage** | Local campaign list | Redemption reserves points and requests an entry. Campaign enforces entry limits. | Drawing stays open until scheduled selection | Campaign saves winners and emits results. Prize fulfillment requires a separate integration. | Non-winner communication is proposed. |
| **Pain points** | unclear odds / cost | "did my entry register?" | silence = doubt | prize delivery delay | suspicion of rigging; feeling of wasted points |
| **Opportunities** | clear cost, entry window, prize | immediate "Entry confirmed for <drawing>" | "draw happens on <date>" countdown | fast prize fulfilment (reuses cashback/voucher pipeline) | **publishable fairness proof** — the draw is re-verifiable from `seed_hex` + HMAC secret (auditable RNG) |

**Moments that matter:** (1) **entry confirmation** — removes "did it work?" doubt; (2) the **result** — winners delighted, and non-winners retained by *credible fairness* (the seeded, audit-replayable draw) rather than feeling cheated.

**KPIs:** entries per drawing; unique entrants; repeat-entry rate; post-draw retention of non-winners; prize-fulfilment time; zero fairness disputes (the seeded-RNG audit is the control — threat-model T-12).

---

## 7. Cross-journey pain points & opportunities

| Theme | Pain | Opportunity (and where it's grounded) |
|---|---|---|
| **Loyalty down** | balance/redeem unavailable | cached balance + "as of HH:MM", suppress Redeem CTA, never block banking (P9, R4) |
| **Notification fatigue** | a push per swipe | batch low-value earns to a daily summary; reserve real-time pushes for tier-up, redemption, expiry (R7) |
| **Expiry loss-aversion** | points vanish unnoticed | 30/60-day `PointsExpiringSoon` nudges with a one-tap "redeem now" |
| **Trust** | "is this fair / correct?" | transaction-linked earn explanations; auditable sweepstakes; polite negative-balance copy |
| **Comprehension** | qualifying vs redeemable confusion | one number to spend (redeemable), one bar to grow (tier); never show raw qualifying |

---

## 8. Journey → system traceability

| Journey | Flow (§4.6) | Key events | Key endpoints |
|---|---|---|---|
| Earn | §4.6.1 | `earn.translated`, `earning.points_earned` | `GET /v2/me/programs/{programId}/balance` and `/transactions` under that program |
| Redeem | §4.6.2 / §4.6.3 | `redemption.completed/failed`, `fulfillment.resume` | `POST /v2/redemptions`, `GET /v2/me/programs/{programId}/redemptions/{id}` |
| Tier Up/Down | Tier projection | Proposed tier notifications | Compatibility `GET /me/programs/{programId}/tier` |
| Sweepstakes | §4.6.5 | `campaign.drawing_completed`, `campaign.winner_selected`, `campaign.drawing_void` | Compatibility `POST /redemptions`, `GET /me/programs/{programId}/campaigns` and `GET /me/programs/{programId}/drawing-entries` |
