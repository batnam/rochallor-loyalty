# Bank Module SDK 0.1.0

Use DSL v2 for ordinary predicates, calculations, groups and caps. Use an authorized
observation feed for external facts, with an observation time, source reference and units.
Use this SDK when the bank owns an algorithm for classifying a card merchant and must
release it separately. The Integration SDK handles messages. Workers belong to the
workflow engine. This package handles neither.

Extract into a clean directory and use Python 3.12. Verify the distribution SHA-256
against the lab report before installation. Run from the extracted directory.

```sh
python3.12 -m venv .venv
. .venv/bin/activate
python -m pip install --only-binary=:all: -r requirements.txt
python -m unittest -v
python module_sdk.py build merchant.wat bank-b maker 1 > merchant.json
python module_sdk.py verify merchant.json
```

The sample returns LOCAL / PARTNER for 5411 and OTHER / REGULAR for 7011.
The only export is classify(i32) -> i32. The input is the numeric value of a
four-digit MCC. The return value indexes the approved group and reason codes.
Change the WAT, tests and label table together. The file stem identifies the
function. Replace bank-b and maker with the deployed bank and employee subject.
Assign a new positive version for every change. The digest covers all manifest
fields, binary, test vectors and output codes. It identifies content. The
authenticated submission binds the author. Never put customer data in test vectors.

In Policy Studio, select the Program, open the bank module panel (`#packages`), paste the
JSON and submit. A different checker reviews the package, including code, tests and
permissions. An administrator then grants the Program access. Each further Program
requires a separate submission, check and grant. Use the selected version in a rule
with `moduleGroup == 'LOCAL'`, simulate and request an independent rule approval.

The program catalogue exposes GRANTED versions. RETIRE removes the version from
new selections while existing rules can finish with it. REVOKE stops execution for
that program. Record a reason, check affected rules and pending cases, and keep the
original digest and saved decision evidence for review. Publish a successor through
the same approval process when replacing a version.

One invocation gets a new store with 10,000 fuel, no memory, no tables, no
imports or WASI. Only binary Wasm up to 16 KiB is accepted. A failed test, import,
trap, overrun or unknown output blocks verification. A missing MCC never produces
a group. No direct source, account, ledger, approval, reservation or order access
exists. The lab covers only CARD_SPEND and a read-only observation feed. Other
protocols, languages, production isolation and real bank authorization remain untested.
