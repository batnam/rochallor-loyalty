"""Small, low-cardinality lab alert set. The exporter supplies aggregate values only."""
LIMITS = {
    "outbox_age_seconds": (60, "integration"),
    "unresolved_source_age_seconds": (60, "earning"),
    "expired_holds": (1, "core"),
    "manual_cashback": (1, "payments"),
    "late_vouchers": (1, "rewards"),
    "settlement_differences": (1, "operations"),
    "approval_review": (1, "operations"),
    "blocked_decisions_5m": (1, "identity"),
    "unhealthy_dependencies": (1, "platform"),
    "bff_probe_milliseconds": (1500, "platform"),
}


def alerts(values):
    if values.keys() != LIMITS.keys() or any(type(v) is not int or v < 0 for v in values.values()):
        raise ValueError("missing or invalid lab measurement")
    return [{"signal": name, "owner": owner, "value": values[name], "threshold": limit}
            for name, (limit, owner) in LIMITS.items() if values[name] >= limit]
