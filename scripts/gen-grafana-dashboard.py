"""Generates monitoring/grafana/dashboards/upi-mesh.json.

Run:  py scripts/gen-grafana-dashboard.py
Editing the JSON by hand is fine too; this script just keeps panel layout tidy.
"""
import json, pathlib

DS = {"type": "prometheus", "uid": "prometheus"}
APP = 'application="upi-mesh"'
panels, next_id = [], [1]

def pid():
    next_id[0] += 1
    return next_id[0] - 1

def row(title, y):
    panels.append({"type": "row", "title": title, "id": pid(), "collapsed": False,
                   "gridPos": {"h": 1, "w": 24, "x": 0, "y": y}, "panels": []})

def stat(title, expr, x, y, w=4, unit="short", desc="", thresholds=None, decimals=0):
    panels.append({
        "type": "stat", "title": title, "id": pid(), "datasource": DS, "description": desc,
        "gridPos": {"h": 4, "w": w, "x": x, "y": y},
        "targets": [{"refId": "A", "datasource": DS, "expr": expr, "instant": True}],
        "options": {"reduceOptions": {"calcs": ["lastNotNull"]}, "colorMode": "value",
                    "graphMode": "none", "textMode": "value"},
        "fieldConfig": {"defaults": {"unit": unit, "decimals": decimals,
            "thresholds": {"mode": "absolute", "steps": thresholds or [{"color": "green", "value": None}]}},
            "overrides": []},
    })

def ts(title, targets, x, y, w=12, h=8, unit="short", stack=False, desc=""):
    panels.append({
        "type": "timeseries", "title": title, "id": pid(), "datasource": DS, "description": desc,
        "gridPos": {"h": h, "w": w, "x": x, "y": y},
        "targets": [{"refId": chr(65 + i), "datasource": DS, "expr": e, "legendFormat": l}
                    for i, (e, l) in enumerate(targets)],
        "options": {"legend": {"displayMode": "list", "placement": "bottom"},
                    "tooltip": {"mode": "multi", "sort": "desc"}},
        "fieldConfig": {"defaults": {"unit": unit, "custom": {
            "drawStyle": "line", "lineWidth": 2, "fillOpacity": 25 if stack else 8,
            "stacking": {"mode": "normal" if stack else "none", "group": "A"},
            "showPoints": "never"}}, "overrides": []},
    })

RED = [{"color": "green", "value": None}, {"color": "red", "value": 1}]

row("Payments", 0)
stat("Settled (last 1h)", 'sum(increase(upi_ingest_total{outcome="SETTLED"}[1h]))', 0, 1,
     desc="Payments that moved money in the last hour.")
stat("₹ settled (last 1h)", "sum(increase(upi_settled_amount_rupees_total[1h]))", 4, 1, unit="currencyINR")
stat("Rejected + invalid (1h)", 'sum(increase(upi_ingest_total{outcome=~"REJECTED|INVALID"}[1h]))', 8, 1,
     thresholds=[{"color": "green", "value": None}, {"color": "orange", "value": 5}])
stat("Duplicates dropped (1h)", 'sum(increase(upi_ingest_total{outcome="DUPLICATE_DROPPED"}[1h]))', 12, 1,
     desc="Same packet delivered by several bridge phones. Dropped by the idempotency check.")
stat("p95 processing time", "histogram_quantile(0.95, sum by (le) (rate(upi_ingest_duration_seconds_bucket[5m])))",
     16, 1, unit="s", decimals=3,
     thresholds=[{"color": "green", "value": None}, {"color": "orange", "value": 0.25}, {"color": "red", "value": 0.5}])
stat("Backend up", 'sum(up{job="upi-mesh"})', 20, 1,
     thresholds=[{"color": "red", "value": None}, {"color": "green", "value": 1}])

ts("Packet outcomes per minute", [('sum by (outcome) (rate(upi_ingest_total[1m])) * 60', "{{outcome}}")],
   0, 5, stack=True, unit="short")
ts("Why payments were rejected / invalid",
   [('sum by (reason) (increase(upi_ingest_total{outcome=~"REJECTED|INVALID"}[5m]))', "{{reason}}")],
   12, 5, stack=True)
ts("Packet processing latency",
   [(f"histogram_quantile({q}, sum by (le) (rate(upi_ingest_duration_seconds_bucket[5m])))", f"p{int(q*100)}")
    for q in (0.5, 0.95, 0.99)], 0, 13, unit="s")
ts("Packets currently in the mesh", [("sum(upi_mesh_packets_held)", "packets held by phones")], 12, 13,
   desc="Encrypted packets sitting on simulated phones, waiting for a bridge to upload them.")

row("API & security", 21)
ts("HTTP requests per second by status",
   [(f'sum by (status) (rate(http_server_requests_seconds_count{{{APP}, uri!~"/actuator.*"}}[1m]))', "{{status}}")],
   0, 22, w=8, unit="reqps")
ts("HTTP p95 latency by endpoint",
   [(f'histogram_quantile(0.95, sum by (le, uri) (rate(http_server_requests_seconds_bucket{{{APP}, uri!~"/actuator.*"}}[5m])))',
     "{{uri}}")], 8, 22, w=8, unit="s")
ts("Logins", [("sum by (result) (increase(upi_auth_logins_total[5m]))", "{{result}}")], 16, 22, w=8)
ts("Rate-limited requests (429)", [("sum by (group) (increase(upi_ratelimit_rejected_total[5m]))", "{{group}}")],
   0, 30, w=8)
ts("PIN lockouts & settlement retries",
   [("sum(increase(upi_pin_lockouts_total[5m]))", "PIN lockouts"),
    ("sum(increase(upi_settlement_retries_total[5m]))", "optimistic-lock retries")], 8, 30, w=8)
stat("Firing alerts", 'count(ALERTS{alertstate="firing"}) or vector(0)', 16, 30, w=8, thresholds=RED,
     desc="Rules in monitoring/prometheus/alerts.yml. Details at http://localhost:9091/alerts")

row("Queue & background jobs", 38)
ts("RabbitMQ queues: waiting messages",
   [('max by (queue) (rabbitmq_detailed_queue_messages{queue=~"upi.settlement.*"})', "{{queue}}")], 0, 39, w=8,
   desc="upi.settlement.q: accepted payments waiting for a worker. upi.settlement.dlq: failed 3 times.")
ts("Upload → settled (queue lag)",
   [(f"histogram_quantile({q}, sum by (le) (rate(upi_settlement_lag_seconds_bucket[5m])))", f"p{int(q*100)}")
    for q in (0.5, 0.95)], 8, 39, w=8, unit="s",
   desc="Time from a bridge delivering a packet to the payment reaching its final state.")
ts("Worker throughput vs accepted",
   [('sum(rate(upi_ingest_total{outcome="ACCEPTED"}[1m]))', "accepted/s (bridges)"),
    ('sum(rate(upi_ingest_total{outcome=~"SETTLED|REJECTED"}[1m]))', "settled+rejected/s (workers)")],
   16, 39, w=8, unit="reqps")
ts("Outbox", [("max(upi_outbox_unpublished)", "not yet confirmed by RabbitMQ"),
              ("max(upi_outbox_given_up)", "given up after 5 sends")], 0, 47, w=8)
stat("Reconciliation mismatches", "max(upi_reconciliation_mismatches)", 8, 47, w=8, thresholds=RED,
     desc="Accounts whose balance disagrees with opening balance + settled payments (last run).")
stat("Last reconciliation", "time() - max(upi_reconciliation_last_run_seconds)", 16, 47, w=8, unit="s",
     thresholds=[{"color": "green", "value": None}, {"color": "orange", "value": 600}, {"color": "red", "value": 900}],
     desc="Seconds since the reconciliation job last ran (every 5 min, on one instance via ShedLock).")

row("JVM & resources", 51)
ts("JVM heap used", [(f'sum(jvm_memory_used_bytes{{{APP}, area="heap"}})', "used"),
                     (f'sum(jvm_memory_max_bytes{{{APP}, area="heap"}})', "max")], 0, 52, w=8, unit="bytes")
ts("DB connection pool (Hikari)", [(f"sum(hikaricp_connections_active{{{APP}}})", "active"),
                                    (f"sum(hikaricp_connections_idle{{{APP}}})", "idle"),
                                    (f"sum(hikaricp_connections_pending{{{APP}}})", "waiting")], 8, 52, w=8)
ts("CPU usage", [(f"max(process_cpu_usage{{{APP}}})", "process"),
                 (f"max(system_cpu_usage{{{APP}}})", "system")], 16, 52, w=8, unit="percentunit")

dash = {
    "uid": "upi-mesh", "title": "UPI Offline Mesh", "tags": ["upi", "spring-boot"],
    "timezone": "browser", "schemaVersion": 41, "version": 1, "editable": True,
    "refresh": "10s", "time": {"from": "now-1h", "to": "now"},
    "annotations": {"list": []}, "templating": {"list": []}, "links": [], "panels": panels,
}
out = pathlib.Path(__file__).resolve().parent.parent / "monitoring/grafana/dashboards/upi-mesh.json"
out.write_text(json.dumps(dash, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")
print(f"wrote {out} with {len(panels)} panels")
