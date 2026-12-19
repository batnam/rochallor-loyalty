"""Repository compatibility tests. The independent wire tests live in test_adapter.py."""
import json
import re
from pathlib import Path

import pytest
import yaml
from jsonschema import Draft202012Validator, FormatChecker

ROOT = Path(__file__).resolve().parents[2]
BRIDGE = ROOT / "src/loyalty-integration-bridge/src/main"
API = yaml.safe_load((ROOT / "docs/asyncapi/loyalty-ingress.yaml").read_text())
SCHEMAS = BRIDGE / "resources/schema"
CHANNELS = ("card_spend", "payment", "reversal", "term_deposit", "customer_lifecycle")
TYPES = {"string": "String", "integer": "Integer", "number": "BigDecimal"}


def shape(field):
    """Compare the constraints understood by both AsyncAPI 2 and JSON Schema 2020-12."""
    result = {key: field[key] for key in ("type", "enum", "minLength", "maxLength", "pattern", "minimum", "maximum", "exclusiveMinimum")
              if key in field}
    if field.get("nullable"):
        result["type"] = [field["type"], "null"]
        if "enum" in result:
            result["enum"] = [*result["enum"], None]
    if "const" in field:
        result["enum"] = [field["const"]]
    if field.get("format") == "date-time":
        result["format"] = "date-time"
    return result


def signature(name):
    java = next((BRIDGE / "java").rglob(name + ".java")).read_text()
    body = re.search(r"public record " + name + r"\(([^)]*)\)", java).group(1)
    return {field: kind for kind, field in (part.split() for part in body.split(","))}


@pytest.mark.parametrize("channel", CHANNELS)
def test_v1_schema_documentation_and_consumer_match(channel):
    name = "".join(part.title() for part in channel.split("_"))
    topic = f"loyalty.ingress.{channel}.v1"
    schema = json.loads((SCHEMAS / (topic + ".json")).read_text())
    Draft202012Validator.check_schema(schema)
    doc = API["components"]["schemas"][name + "Payload"]
    assert API["channels"][topic]["publish"]["message"]["$ref"].endswith("/" + name)
    assert set(doc["required"]) == set(schema["required"])
    assert {k: shape(v) for k, v in doc["properties"].items()} == {
        k: shape(v) for k, v in schema["properties"].items()}
    types = {k: TYPES[v["type"][0] if isinstance(v["type"], list) else v["type"]]
             for k, v in schema["properties"].items()}
    types.update(customerId="Long", occurredAt="Instant")
    assert signature(name + "Ingress") == types
    validator = Draft202012Validator(schema, format_checker=FormatChecker())
    for example in API["components"]["messages"][name]["examples"]:
        validator.validate(example["payload"])
        for required in schema["required"]:
            incomplete = {k: v for k, v in example["payload"].items() if k != required}
            assert not validator.is_valid(incomplete), required


def test_v2_identity_and_money():
    v2 = API["channels"]["loyalty.ingress.v2"]["publish"]["message"]["payload"]
    assert set(v2["required"]) == {"schemaVersion", "source", "externalId", "channel", "event"}
    assert set(v2["properties"]["channel"]["enum"]) == set(CHANNELS)
    event = v2["properties"]["event"]["properties"]
    assert event["amountMinor"] == {"type": "integer", "minimum": 1, "maximum": 2**63 - 1}
    assert set(event["currency"]["enum"]) == {"VND", "USD", "THB"}
    core = yaml.safe_load((ROOT / "docs/openapi/internal/loyalty-core.yaml").read_text())
    identity = core["components"]["schemas"]["ExternalCustomer"]
    mobile = yaml.safe_load((ROOT / "docs/openapi/loyalty-mobile-bff.yaml").read_text())
    for key, header in (("source", "IdentitySource"), ("externalId", "ExternalId")):
        assert key in identity["required"]
        assert shape(identity["properties"][key]) == shape(v2["properties"][key])
        parameter = mobile["components"]["parameters"][header]
        assert parameter["in"] == "header" and parameter["required"]
        assert shape(parameter["schema"]) == shape(v2["properties"][key])


def test_previous_contract_is_still_readable():
    pinned = json.loads(Path(__file__).with_name("contracts-1.0.json").read_text())
    for channel, old in pinned.items():
        schema = json.loads((SCHEMAS / f"loyalty.ingress.{channel}.v1.json").read_text())
        assert schema["additionalProperties"] is True
        assert sorted(schema["required"]) == old["required"], channel
        for field, expected in old["properties"].items():
            assert shape(schema["properties"][field]) == expected, (channel, field)


def test_versioned_adapter_contract():
    document = yaml.safe_load((ROOT / "docs/openapi/bank-adapter.yaml").read_text())
    baseline = json.loads(Path(__file__).with_name("adapter-1.0.json").read_text())
    assert document["info"]["version"] == "1.0.0"
    for path, method in baseline["operations"].items():
        assert method in document["paths"][path]
    schemas = document["components"]["schemas"]
    for name, expected in baseline["schemas"].items():
        schema = schemas[name]
        assert sorted(schema["required"]) == expected["required"]
        for field, old in expected["properties"].items():
            assert shape(schema["properties"][field]) == old
    envelope = API["channels"]["loyalty.ingress.v2"]["publish"]["message"]["payload"]
    assert schemas["Money"]["properties"] == {
        key: {**value, **({"format": "int64"} if key == "amountMinor" else {})}
        for key, value in envelope["properties"]["event"]["properties"].items() if key in ("currency", "amountMinor")}
    for field in ("source", "externalId"):
        assert schemas["Customer"]["properties"][field] == envelope["properties"][field]


@pytest.mark.parametrize("channel", CHANNELS)
def test_v2_channel_fields_match_bridge(channel):
    validator = Draft202012Validator(API["channels"]["loyalty.ingress.v2"]["publish"]["message"]["payload"])
    name = "".join(part.title() for part in channel.split("_"))
    example = API["components"]["messages"][name]["examples"][0]["payload"]
    event = {k: v for k, v in example.items() if k not in ("customerId", "schemaVersion", "amount", "currency")}
    if channel != "customer_lifecycle":
        event.update(amountMinor=100, currency="THB")
    envelope = {"schemaVersion": 2, "source": "BANK", "externalId": "001", "channel": channel, "event": event}
    validator.validate(envelope)
    required = set(API["components"]["schemas"][name + "Payload"]["required"]) - {"customerId", "schemaVersion", "amount"}
    if channel != "customer_lifecycle":
        required.update(("amountMinor", "currency"))
    for field in required:
        incomplete = {k: v for k, v in event.items() if k != field}
        assert not validator.is_valid({**envelope, "event": incomplete}), field
    forbidden = {"amount": 1, "customerId": 5, "schemaVersion": 2, "externalId": "002"}
    if channel == "customer_lifecycle":
        forbidden.update(amountMinor=1, currency="USD")
    for key, value in forbidden.items():
        assert not validator.is_valid({**envelope, "event": {**event, key: value}}), key
