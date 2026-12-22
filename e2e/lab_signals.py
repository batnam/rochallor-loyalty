"""Collect read-only lab measurements and local routes. Never sends alerts externally."""
import json
import sys
import time

import requests

import config
from database import psql
from reconcile import report

sys.path.insert(0, str(config.REPO_ROOT))
from deployment.monitoring.signals import alerts


def measure():
    unhealthy = 0
    latency = 0
    for service, url in config.HEALTH_TARGETS.items():
        start = time.monotonic()
        try:
            response = requests.get(url, timeout=3)
            if response.status_code != 200 or service != "wiremock" and response.json().get("status") != "UP":
                unhealthy += 1
        except (requests.RequestException, ValueError):
            unhealthy += 1
        if service.endswith("-bff"):
            latency = max(latency, int((time.monotonic() - start) * 1000))
    if unhealthy:
        return {"partial": True, "alerts": [{"signal": "unhealthy_dependencies", "owner": "platform",
                                            "value": unhealthy, "threshold": 1}]}
    audit = report()
    values = {
        "unhealthy_dependencies": unhealthy,
        "bff_probe_milliseconds": latency,
        "outbox_age_seconds": max(int(psql(name, """
            SELECT greatest(0,extract(epoch FROM now()-min(created_at))::int) FROM outbox WHERE status<>'SENT'
        """)) for name in ("core", "earning", "redemption")),
        "unresolved_source_age_seconds": int(psql("earning", """
            SELECT greatest(0,extract(epoch FROM now()-min(received_at))::int) FROM earn_event_log
            WHERE resolution IS NULL OR resolution NOT IN ('TARGETS','NO_ELIGIBLE_MEMBERS')
        """)),
        "expired_holds": int(psql("core", """
            SELECT count(*) FROM point_reservation WHERE status IN ('HELD','RECONCILING') AND held_until<now()
        """)),
        "manual_cashback": sum(bool(case["manualReview"]) for case in audit["paymentsOps"]),
        "late_vouchers": len(audit["voucherOps"]),
        "settlement_differences": sum(not issue.endswith("outbox backlog")
                                      and issue not in ("undelivered earn request", "unresolved earn source")
                                      for issue in audit["issues"]),
        "approval_review": int(psql("core", """
            SELECT count(*) FROM approval_request WHERE status='REVIEW'
               OR (status='APPLYING' AND updated_at<now()-interval '1 minute')
        """)),
        "blocked_decisions_5m": int(psql("core", """
            SELECT count(*) FROM core_audit_log WHERE action='DECISION_BLOCKED'
                AND occurred_at>=now()-interval '5 minutes'
        """)),
    }
    return {"partial": False, "values": values, "alerts": alerts(values)}


if __name__ == "__main__":
    print(json.dumps(measure(), indent=2, sort_keys=True))
