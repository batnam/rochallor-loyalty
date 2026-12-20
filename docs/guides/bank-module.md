# Build a custom Bank Module

A bank gives members **23 points per eligible grocery purchase**, up to **50 points per member** for the life of this policy. Initially only MCC `5411` qualifies. A second version also accepts `5499`. The campaign team owns the points and cap. The bank team independently owns the category list.

For two fixed codes, a [DSL condition](../dsl/business-policies.md) is simpler. This exercise shows what changes when a team needs to approve, reuse and withdraw a classification separately. [Compare the two bank SDKs](bank-sdks.md) if you are connecting a payment feed.

**What you will produce** — two verified JSON packages, two matching rule templates and test results. Everything on this page runs offline after installation. No service, credentials or real customer data are needed. The [next page](bank-module-rollout.md) covers deployment and checking real ledger movements in an isolated lab.

## 1. Prepare a clean workspace

Use Bash, Python 3.12 and the Loyalty source checkout. Start at the repository root. Run the blocks in order in the same shell. Keep the printed directory until you have finished the rollout exercise.

```bash
WORK=$(mktemp -d)
echo "$WORK"
cp sdk/bank-module-sdk/{module_sdk.py,merchant.wat,test_sdk.py,requirements.txt} "$WORK/"
cd "$WORK"
python3.12 -m venv .venv
source .venv/bin/activate
python -m pip install --only-binary=:all: -r requirements.txt
python -m unittest -v
```

If you received `bank-module-sdk-0.1.0.tar.gz`, verify its checksum, extract it into a fresh directory and start at the `python3.12` line inside the extracted folder. Use the **Module** archive for this tutorial. The Integration SDK has different contents.

Expect three passing tests. Build the supplied example once to verify your tools.

```bash
python module_sdk.py build merchant.wat bank-b maker 1 > merchant.json
python module_sdk.py verify merchant.json
```

Look for `"tested": 2`, SDK `0.1.0` and a digest. The built-in example checks the first two digits (`54`) and returns `LOCAL / PARTNER` for `5411` and `OTHER / REGULAR` for `7011`. It would accept `5499` too. Our first version must be more selective.

## 2. Decide what the classifier can see

The merchant category code arrives as four ASCII digits. Keep it as text in the event and tests, including leading zeroes. The runner checks that format, converts the value to an integer and calls `classify(i32) -> i32`. The integer result selects an entry from an ordered output list, starting at zero.

| Event MCC | v1 result | v2 result | Policy effect before caps |
|---|---|---|---|
| `"5411"` | 1 · GROCERY / SUPERMARKET | 1 · GROCERY / SUPERMARKET | 23 in both versions |
| `"5499"` | 0 · OTHER / OUTSIDE_LIST | 2 · GROCERY / SPECIALTY | 0 in v1, 23 in v2 |
| `"7011"` or `"0541"` | 0 · OTHER / OUTSIDE_LIST | 0 · OTHER / OUTSIDE_LIST | 0 in both versions |
| Absent, numeric `5411` or `"541"` | Invalid | Invalid | Investigate the missing input. A missing code cannot prove `OTHER`. |

**Can I add another input?** The current SDK accepts only `mcc` for `CARD_SPEND`. Editing `permissions` or `input` fails verification. Combine `moduleGroup` with `amount` or `currency` in the rule. Use an [authorized Observation](customization.md) for an external score. A new function signature would require coordinated changes in the SDK, runner and Earning.

## 3. Write the two functions

Both files must be named `grocery.wat`. The SDK takes the module ID from the file name. Separate folders let you retain both revisions with a stable ID.

```bash
mkdir v1 v2
cat > v1/grocery.wat <<'WAT'
(module
  (func (export "classify") (param $mcc i32) (result i32)
    (i32.eq (local.get $mcc) (i32.const 5411))))
WAT

cat > v2/grocery.wat <<'WAT'
(module
  (func (export "classify") (param $mcc i32) (result i32)
    (if (result i32) (i32.eq (local.get $mcc) (i32.const 5411))
      (then (i32.const 1))
      (else
        (if (result i32) (i32.eq (local.get $mcc) (i32.const 5499))
          (then (i32.const 2))
          (else (i32.const 0)))))))
WAT
```

In v1, `i32.eq` returns 1 for a match and 0 otherwise. In v2, the second comparison gives a new expense category its own reason. Both qualifying categories share the same group, so the points expression can stay the same.

## 4. Customize the output table and tests

The stock `build` command supplies the merchant example's labels and tests. A new WAT file alone would leave those defaults in place. This small builder uses the SDK's Python functions to replace both **before** calculating the final digest. It also prepares a DSL v2 rule template for each version.

```bash
cat > build_grocery.py <<'PY'
import json
import sys
from pathlib import Path

from module_sdk import build, classify, inspect_package, seal

bank, author = sys.argv[1:]
for version in (1, 2):
    folder = Path(f"v{version}")
    artifact = build(folder / "grocery.wat", bank, author, version)["artifact"]
    artifact["outputs"] = [
        {"group": "OTHER", "reason": "OUTSIDE_LIST"},
        {"group": "GROCERY", "reason": "SUPERMARKET"},
    ]
    artifact["tests"] = {"5411": 1, "5499": 0, "7011": 0, "0541": 0}
    if version == 2:
        artifact["outputs"].append({"group": "GROCERY", "reason": "SPECIALTY"})
        artifact["tests"]["5499"] = 2

    package = seal(artifact)
    print(folder, inspect_package(package))
    for mcc in artifact["tests"]:
        result = classify(package, mcc)
        print(mcc, result["group"], result["reason"])

    policy = {
        "dslVersion": 2, "earnSource": "CARD_SPEND",
        "module": {"id": "grocery", "version": version, "digest": package["digest"]},
        "groups": {"bonus": "STACK"}, "window": "LIFE", "limit": 50,
        "benefits": [{"key": "basket", "group": "bonus", "priority": 0,
                      "when": "moduleGroup == 'GROCERY'", "points": "23", "balance": "BOTH"}],
    }
    (folder / "package.json").write_text(json.dumps(package, indent=2))
    (folder / "policy.json").write_text(json.dumps(policy, indent=2))
PY

python build_grocery.py bank-b maker
python module_sdk.py verify v1/package.json
python module_sdk.py verify v2/package.json
```

Each verification should report **4 tested codes**. Check the printed groups and reasons against the table above. The two digests must differ. `bank-b` is the lab bank ID and `maker` is its submitting employee subject. For another deployment, substitute the configured bank and the authenticated maker **during the build**. After a submission, use a fresh positive version for any change to code, authorship, tests or labels.

| File | Where it goes |
|---|---|
| `grocery.wat` and `build_grocery.py` | Source control and independent code review |
| `package.json` | Package panel in Policy Studio. Contains the Wasm binary, manifest, labels, tests and digest. |
| `policy.json` | Rule editor after a Program grant. References the package by ID, version and digest. Check the predecessor before saving a successor. |

## 5. Prove a mistake is caught

This negative test works in memory. It intentionally expects `5499` to qualify in v1. Recomputing the digest lets the verifier reach the behavior test.

```bash
python - <<'PY'
import json
from pathlib import Path
from module_sdk import Invalid, inspect_package, seal

a = json.loads(Path("v1/package.json").read_text())["artifact"]
a["tests"]["5499"] = 1
try:
    inspect_package(seal(a))
except Invalid as exc:
    if str(exc) != "CONTRACT_TEST_FAILED":
        raise
    print(exc)
else:
    raise SystemExit("The incorrect expectation passed unexpectedly")
PY
```

Expected output is `CONTRACT_TEST_FAILED`. The on-disk packages are unchanged. A digest identifies the exact content. A separate authenticated submission and review establish who supplied and accepted it.

## What to check before handing over

- Export only `classify(i32) -> i32`. The lab permits no imports, WASI, memories or tables. Keep the Wasm binary within 16 KiB. Each call has 10,000 fuel units, a limit on execution work.
- Use 2–32 output entries and 2–32 test vectors. Exercise every output index. Group and reason codes start with an uppercase letter and contain at most 32 uppercase letters, digits or underscores in total.
- Test one accepted code, one excluded code, a boundary case and each new reason. Test malformed inputs outside the package because every packaged test must succeed.
- Keep the old package, digest, test results and rule ID. The **SDK version** (`0.1.0`), **classifier version** (`1` or `2`) and **rule revision** assigned by Earning change independently.

Next, [run the two versions in Policy Studio](bank-module-rollout.md), compare their awards and practice a rollback.
