# Choose a bank SDK

**Start with the change you need.** If a purchase arrives in a different format, change the adapter. If a campaign changes from 10 to 23 points, edit its policy. If a bank team owns a classification algorithm that several Programs must review and adopt independently, package the algorithm as a module.

| Question | Bank Integration SDK 1.0.0 | Bank Module SDK 0.1.0 |
|---|---|---|
| Who uses it? | The team connecting a bank or payment provider | The team maintaining a merchant classifier |
| Where does it run? | In the bank's adapter or integration service | A developer builds the package offline. Earning calls a private runner with a specific approved version. |
| What goes in? | Bank identifiers, payment stage, timestamp, amount and currency, or a payout order | One four-digit merchant category code (MCC) from a `CARD_SPEND` event |
| What comes out? | A standard event, a skipped stage, a validation error or a payment receipt | A group for the policy and a reason for audit |
| What ships? | A Java 25 library, a reference HTTP adapter, schemas, sample profiles and Python contract tests | A Python 3.12 toolkit, Wasmtime dependency, WebAssembly text example and tests |
| Who controls changes? | The integration team tests and deploys a compatible adapter | A maker submits a package, a checker approves it, an administrator grants it to a Program and a rule goes through its own approval |
| Where do I start? | [Connect a bank](integration.md) | [Build a grocery classifier](bank-module.md) |

The SDK versions are independent. A bank can implement the wire contracts in another language. A deployment using standard earning rules can run without a module runner.

A third library, [workflow-sdk-java 1.1.2](workflow-engine.md), runs the voucher worker inside Redemption. Loyalty maintainers manage this Maven dependency. A bank writing an adapter or a merchant classifier does not need to install it.

## Where the SDKs fit

Read the solid arrows from the bank systems down to the ledger. Follow the dashed arrows from the Module SDK to see how the bank supplies the classifier. The two paths meet in Earning, where the rule selects an approved version.

```mermaid
flowchart TB
    CB["Core Banking"]
    CS["Card Management System"]
    PH["Payment Hub"]
    subgraph Layer["Bank Integration Layer"]
        Adapter["Bank Adapter<br/>Bank Integration SDK"]
    end
    CB --> Adapter
    CS --> Adapter
    PH <-->|Bank requests and receipts| Adapter
    subgraph Loyalty["Rochallor Loyalty"]
        K["Kafka"] --> Bridge["Integration Bridge"]
        Bridge -->|Translated event| Earn["Earning Service"]
        Earn --> Policy["Policy Engine"]
        Policy --> Rules["DSL Rules"]
        Policy -->|Package and MCC| Runner["Module Runner"]
        Runner -->|Run classify| Wasm["Bank Module<br/>WebAssembly"]
        Runner -->|Classification| Policy
        Policy -->|Award after caps| Core["Core / Points Ledger"]
        Store[("Module packages and Program grants")]
    end
    Adapter -->|Standardized events| K
    SDK["Bank Module SDK"] -.->|Build and verify| Studio["Policy Studio"]
    Studio -.->|Approve and grant via Admin BFF| Store
    Store -.->|Check access and load pinned version| Earn
```

**Before a purchase**, the bank submits the package through Policy Studio. Earning records the package and Program access. A separate rule approval binds the classifier ID, version and digest. **During a purchase**, Earning calls the runner only if the selected rule needs a classification. The runner executes the Wasm function for that request. The bank's SDK tools stay off the transaction path.

## Follow a card purchase

A supermarket purchase settles. The bank sends the original transaction ID, purchase time, stable customer reference, exact amount and MCC. The member has already enrolled. The rule in this example gives 23 points for qualifying grocery purchases.

```mermaid
flowchart TD
    B["Bank card system"] --> A["Bank adapter · Integration SDK"]
    A -->|Settled purchase| K["Kafka · loyalty.ingress.v2"]
    K --> T["Integration Bridge"]
    T --> E["Earning · select Program and rule at purchase time"]
    E --> M{"Does this rule use a module?"}
    M -->|No| P["Evaluate policy and apply caps"]
    M -->|Yes| R["Private Wasmtime runner"]
    R -->|Group and reason| P
    P -->|Award request| C["Core · ledger and balances"]
    D["Developer · Module SDK"] -->|Versioned package| S["Policy Studio · review and Program grant"]
    S -->|Approved reference in rule| E
```

1. **Adapter.** `BankContract.mapCard` produces an envelope for `SETTLED`. Initiated, authorized and cancelled stages produce no purchase. The sender still has to publish the event and check broker acknowledgement.
2. **Bridge.** The `card_spend` channel becomes `CARD_SPEND`. A supplied `event.mcc` reaches the earning facts as `mcc`.
3. **Earning.** For a rule bound to a module, Earning checks the Program grant and sends the pinned package and MCC to the runner. The function sees only the integer MCC. Earning exposes the returned group as `moduleGroup` and keeps the reason and digest with the decision.
4. **Policy and ledger.** The policy chooses the points and applies the remaining limit. Core posts the accepted movement. A classifier cannot write to an account or award points.

!!! warning "Check the adapter output before debugging the rule"
    The reference Java `/map/card` response contains `eventId`, `occurredAt`, `amountMinor` and `currency` inside `event`. Its `CardSpend` record omits `mcc`. Adding `mcc` to the HTTP request alone will not forward it. For a classifier, have your adapter preserve the original four-character string in `event.mcc` before publishing. Validate the final Kafka envelope, including leading zeroes. Use a synthetic event for the [worked example](bank-module-rollout.md#check-an-actual-purchase).

When converting an existing adapter, compare an eligible transaction, an ineligible transaction and a missing code. Preserve the ID and timestamp on retry. Never infer an MCC from the amount, insert a placeholder for missing data or accept a caller's classification as evidence.

## Why Python and WebAssembly appear together

The Java services continue to own policy evaluation, access checks and the ledger. Python lets the offline tool and the private HTTP runner reuse the same validation and execution code in `module_sdk.py`. This keeps the packaged tests and the deployed runner on the same calling convention.

| Component | Job |
|---|---|
| `merchant.wat` or your own `grocery.wat` | Human-readable WebAssembly text (WAT) defining one function |
| `module_sdk.py` | Converts WAT to Wasm, builds and checks a JSON package, and executes test vectors with Wasmtime |
| `deployment/module-runner/server.py` | Uses that same Python module to handle private `/inspect` and `/classify` requests |
| Java `ModuleRunner` in Earning | Checks the response digest, labels and resource usage, then passes the classification back to the policy |

The bank submits a JSON package containing a Wasm binary. Python runs the tools and host. Uploading a Python script, a Java JAR or a workflow worker is outside the module contract. The integration SDK also uses Python for its contract tests, independently of the module runner.

## Decide whether you need a module

| Requirement | Use | Why |
|---|---|---|
| Change the rate, add a weekend multiplier, match two fixed MCCs or impose a cap | [Policy Studio and DSL v2](../dsl/business-policies.md) | The rule can already express these conditions and calculations. |
| Read a bank score known at purchase time | [An authorized Observation](customization.md) | Earning can check its source, time, unit and freshness. A module has no network access. |
| Maintain an independently approved MCC classification | [Bank Module SDK](bank-module.md) | Programs can adopt, compare and withdraw specific versions. |
| Require a handoff to an external approval process | [Workflow routing](../supporting-artifacts/extension-lab.md#routing-and-recovery) | The workflow tracks work. The bank checker decides. |
| Determine whether one particular shop is a partner | A trusted merchant identifier or an authorized external fact | MCC identifies a category. Two shops can have the same code. |

The examples use synthetic data. The [verification report](../supporting-artifacts/extension-verification.md) records the tested lab scope and remaining work before a bank pilot.
