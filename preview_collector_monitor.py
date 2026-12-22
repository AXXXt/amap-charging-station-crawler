"""Loopback-only monitor preview with live reads and a separate sample view."""
import random
import sqlite3
import time
from datetime import datetime, timezone
from typing import Literal, Optional

import pymysql
import uvicorn
from fastapi import FastAPI, HTTPException, Query, Response
from fastapi.responses import RedirectResponse
from starlette.middleware.trustedhost import TrustedHostMiddleware

import api_server
import collector_competitors
import collector_monitor as monitor
import collector_health
import fleet_control


app = FastAPI(docs_url=None, redoc_url=None, openapi_url=None)
app.add_middleware(TrustedHostMiddleware, allowed_hosts=["127.0.0.1", "localhost"])
@app.get("/")
@app.get("/collector-monitor")
@app.get("/station-dashboard")
def preview_page(preview: bool = False, demo: bool = False):
    if not preview:
        return RedirectResponse("/station-dashboard?preview=1" + ("&demo=1" if demo else ""))
    return api_server.collector_monitor_page()


for path in ("/station-dashboard/{asset}", "/collector-monitor/{asset}"):
    app.add_api_route(path, api_server.collector_monitor_asset, methods=["GET"])


DEMO_CATALOG_SIZES = {"tasks": 2986, "archive": 3045}
DEMO_REVIEW_STARTED_AT = int(time.time()) - 1200


def demo_receipts(now):
    rng = random.Random(42)
    devices = [("demo-b1", "百度设备 01", "com.baidu.BaiduMap"),
               ("demo-b2", "百度设备 02", "com.baidu.BaiduMap"),
               ("demo-a1", "高德设备 01", "com.autonavi.minimap"),
               ("demo-a2", "高德设备 02", "com.autonavi.minimap")]
    scopes = list(monitor.SCOPES)
    membership = [{"batch_id": batch, "scope_key": scope, "source_key": f"{batch}-{number}",
                   "station_name": ("大象超充（物流园站）" if batch == 10 else "力氪汽车充电站（广源）") + f"·{number + 1:04d}",
                   "city": "昆明市", "station_address": f"物流园示例道路 {number + 1} 号（演示）",
                   "round_id": batch, "round_started_at": now - (3 * 3600 if batch == 10 else 3 * 86400),
                   "round_snapshots": 0}
                  for batch, scope, count in zip((10, 11), scopes, (1080, 138)) for number in range(count)]
    receipts = []
    seen_split = set()
    today_start = monitor.midnight(now)

    def record(member, scope_index, stamp, cross):
        if stamp >= now:
            return
        device_index = rng.randrange(2) if scope_index == 0 else 2
        if cross:
            device_index = 2 if scope_index == 0 else 0
        if device_index == 1 and stamp > now - 900:
            device_index = 0
        variant = int(member['source_key'].split('-')[1]) % 7
        price = {} if variant in (3, 5) else {'currentPrice': '0.82', 'priceTrendTitle': '全时段统一电价'} if variant == 4 else {'fastPrices': [{'time':'00:00-08:00','totalPrice':'0.67'}]}
        idle = 0 if variant in (2, 5) else 3
        if variant == 6:
            key = (member['source_key'], monitor.midnight(stamp))
            if key in seen_split:
                price = {}
            else:
                idle = 0
                seen_split.add(key)
        receipts.append({"price_json": price, "pile_idle": idle, "source_key": member["source_key"], "device_id": devices[device_index][0],
                         "received_at": stamp, "collector_scope": scopes[1 - scope_index if cross else scope_index],
                         "supplement_batch": member["batch_id"] if cross else None})
        if not cross and stamp >= member["round_started_at"]:
            member["round_snapshots"] += 1

    for index, member in enumerate(membership):
        scope_index = scopes.index(member["scope_key"])
        station_index = int(member["source_key"].split("-")[1])
        cross = (scope_index == 0 and index % 61 == 0) or (scope_index == 1 and station_index == 0)
        # Yesterday is a full day; today's ongoing collection has fewer covered stations.
        if station_index < (840, 119)[scope_index]:
            stamp = today_start - monitor.DAY_SECONDS + rng.randrange(monitor.DAY_SECONDS)
            record(member, scope_index, stamp, cross)
            if station_index % 19 == 0:
                record(member, scope_index, stamp, cross)
        if station_index < (265, 98)[scope_index]:
            stamp = today_start + rng.randrange(max(1, now - today_start))
            record(member, scope_index, stamp, cross)
            if now > today_start and (station_index % 23 == 0 or station_index in (6, 13)):
                second_stamp = min(now - 1, stamp + rng.randint(25, 3800))
                record(member, scope_index, second_stamp, cross)
    rounds = []
    for batch, scope, number, elapsed, previous_elapsed in ((10, scopes[0], 36, 3 * 3600, 5 * 3600),
                                                            (11, scopes[1], 18, 3 * 86400, 21 * 3600)):
        for current in (True, False):
            display_number = number if current else number - 1
            rounds.append({"batch_id": batch, "scope_key": scope, "round_id": batch if current else batch - 2,
                           "round_no": 1000071 + display_number, "display_number": display_number,
                           "status": "RUNNING" if current else "COMPLETED",
                           "is_current": current, "started_at": now - elapsed - (0 if current else previous_elapsed),
                           "finished_at": None if current else now - elapsed})
    tasks = []
    supplements = []
    for scope, limit in zip(scopes, (265, 98)):
        other = next(p for p in scopes if p != scope)
        totals = dict(pending=0, running=0, failed_today=0)
        for n, member in enumerate(m for m in membership if m['scope_key'] == scope):
            owner = monitor.SCOPES[scope]
            status = 'COMPLETED' if n < limit else 'RUNNING' if n == limit else 'FAILED' if n % 5 == 0 else 'PENDING'
            attempt = (2 if n % 4 == 0 else 1) if status != 'PENDING' else int(n % 6 == 0)
            stamp = now - (n * 41 % 3500) - 15
            task = dict(source_key=member['source_key'], owner=owner, executor=owner, status=status, attempt=attempt,
                        max_attempts=2, available=now-1800, started=stamp-180 if attempt else 0, updated=stamp,
                        finished=stamp if status in ('FAILED','COMPLETED') else 0, round_status='RUNNING', current_round=True,
                        last_error='打开搜索页失败' if status=='FAILED' else '', progress={'_monitorRetryAt':stamp-60} if attempt==2 else {})
            tasks.append(task)
            if n >= limit and n % 31 == 0:
                status = 'RUNNING' if not totals['running'] else 'PENDING'
                totals['running' if status=='RUNNING' else 'pending'] += 1
                tasks.append({**task, 'target_scope_key':other, 'executor':monitor.SCOPES[other], 'status':status,
                              'attempt':int(status=='RUNNING'), 'started': now-120 if status=='RUNNING' else 0,
                              'finished':0, 'current_round': n%2==0, 'last_error':'', 'progress':{}})
        supplements.append({'batch_id': member['batch_id'], 'scope_key':scope, 'target_scope_key':other, **totals})
    return monitor.summarize_ingestion(now, membership, receipts, receipts, True, tasks=tasks,
                                      rounds=rounds, supplement_tasks=supplements, catalogs=DEMO_CATALOG_SIZES), devices


def demo_operations(devices, now, **filters):
    import json

    conn = sqlite3.connect(":memory:")
    conn.row_factory = sqlite3.Row
    try:
        conn.execute("""CREATE TABLE collector_device(id TEXT PRIMARY KEY, name TEXT,
            capabilities TEXT, app_version TEXT, status TEXT, last_heartbeat_at TEXT, current_task_id TEXT,
            device_code TEXT, adb_serial TEXT, last_error TEXT, updated_at TEXT)""")
        fleet_control.init_schema(conn)
        monitor.init_schema(conn)
        collector_health.init_schema(conn)
        conn.execute("INSERT INTO monitor_alert(device_id,kind,opened) VALUES('demo-b2','LOW',?)", (now-125,))
        conn.execute("INSERT INTO monitor_alert(device_id,kind,opened,closed) VALUES('demo-a1','LOCKED',?,?)", (now-450,now-400))
        for index, (device_id, name, package) in enumerate(devices):
            capabilities = {"targetPackage": package, "fleetStopSupported": True, "remoteDeviceControl": 1,
                            "remoteMapRestart": 1,
                            "health": {"version":1, "battery": [93,12,78,60][index], "plugged": index != 1,
                                       "tempTenths": 346, "network": "WIFI", "voltageMv": 4200, "freeMb": 23810,
                                       "screenOn": True, "locked": False, "shizuku":"READY", "capture":"DISABLED",
                                       "mapVersion": "21.5.0" if index < 2 else "17.05.0"},
                            "collectionRunning": index < 3, "accessibilityConnected": True,
                            "collectionMode": "DEVICE_DISPATCH" if index < 2 else "PRIORITY_DETAIL"}
            if index < 2:
                capabilities.update(deepSeekRecoveryTelemetry=True, deepSeekRecoveryEnabled=True)
            heartbeat = datetime.fromtimestamp(now - (900 if index == 3 else 15), timezone.utc).isoformat()
            conn.execute("INSERT INTO collector_device VALUES(?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?)",
                         (device_id, name, json.dumps(capabilities), "0.1.75" if index < 2 else "0.1.42.28",
                          "RUNNING" if index < 3 else "IDLE", heartbeat,
                          ("BD-" if index < 2 else "AM-") + device_id, "", "", heartbeat))
            monitor.record_heartbeat(conn, device_id, capabilities, None, now-1500)
            if index == 1:
                monitor.record_task_step(conn, device_id, '', 'BAIDU_REST', now-600)
            elif index == 2:
                monitor.record_heartbeat(conn, device_id, {**capabilities, 'plannedRestKind':'COOLDOWN',
                                         'plannedRestSeconds':90}, heartbeat, now)
            elif index != 3:
                task_id = 'sample-active-' + str(index)
                conn.execute('UPDATE collector_device SET current_task_id=? WHERE id=?', (task_id, device_id))
                monitor.record_task_step(conn, device_id, task_id, 'SEARCH', now-90)
        pattern = [("SEARCH_INPUT", "STAGE_TIMEOUT", "RESUMED", "DECISION", "PAUSE_AND_BACK"),
                   ("OPEN_DETAIL", "POPUP", "RESUMED", "DECISION", "CLICK_NODE"),
                   ("SEARCH", "UNEXPECTED_PAGE", "REJECTED", "DECISION", "PAUSE_AND_BACK"),
                   ("SEARCH_INPUT", "STAGE_TIMEOUT", "NO_ACTION", "TIMEOUT", None)]
        today = monitor.midnight(now)
        for day, count in enumerate((8, 0, 16, 11, 20, 9, 24)):
            start = today - (monitor.RECOVERY_TREND_DAYS - 1 - day) * monitor.DAY_SECONDS
            end = now if start == today else start + 18 * 3600
            results = pattern[:3] if day in (3, 4) else pattern
            for index in range(count):
                age = count - 1 - index
                stage, cause, outcome, model, action = results[age % len(results)]
                usage = None
                if day > 0 and model != "TIMEOUT" and not (day == 2 and index % 2 == 0):
                    prompt, completion = 680 + (index * 83 + day * 131) % 1100, 28 + index % 31
                    usage = monitor.RecoveryUsage(promptTokens=prompt, completionTokens=completion,
                                                  totalTokens=prompt + completion)
                event = monitor.RecoveryEvent(invocationId=f"00000000-0000-4000-8000-{day * 100 + index:012x}",
                    stage=stage, cause=cause, outcome=outcome, modelStatus=model, action=action,
                    modelMs=10_000 if model == "TIMEOUT" else 810 + index * 37,
                    appliedActions=int(outcome == "RESUMED"), usage=usage)
                monitor.save_event(conn, devices[index % 2][0], event, max(start, end - 45 - age * 95))
        return monitor.read_operations(conn, now=now, **filters)
    finally:
        conn.close()


def live_ingestion():
    try:
        return api_server._monitor_ingestion()
    except (pymysql.MySQLError, RuntimeError):
        return None


def live_operations(**filters):
    try:
        return monitor.read_operations_db(api_server.MOBILE_DB_PATH, **filters)
    except sqlite3.Error:
        return None


@app.get("/api/v1/collector-monitor")
def snapshot(response: Response, demo: bool = False, outcome: Optional[str] = Query(None, max_length=32),
             device_id: Optional[str] = Query(None, max_length=64), before: Optional[int] = Query(None, gt=0),
             log_days: Literal["1", "7"] = Query("1")):
    response.headers["Cache-Control"] = "no-store"
    filters = dict(outcome=outcome, device_id=device_id, before=before, log_days=int(log_days))
    if demo:
        now = int(time.time())
        ingestion, devices = demo_receipts(now)
        operations = demo_operations(devices, now, **filters)
        roster = monitor.MonitorDeviceRoster(phones=[
            monitor.MonitorPhone(id="sample-01", name="K60", clients={"BAIDU": ["demo-b1"], "AMAP": ["demo-a2"]}),
            monitor.MonitorPhone(id="sample-02", name="小米 8 青春版", clients={"BAIDU": ["demo-b2"]}),
            monitor.MonitorPhone(id="sample-03", name="小米 8 青春版", clients={"AMAP": ["demo-a1"]}),
        ])
        device_view = monitor.build_device_view(ingestion, operations, roster)
        description = "演示数据 · 入库、设备和恢复日志均为样例"
    else:
        ingestion = live_ingestion()
        operations = live_operations(**filters)
        device_view = monitor.read_device_view(ingestion, operations, api_server.MOBILE_DB_PATH)
        description = "本机只读预览 · 入库来自数据库，心跳来自本机登记"
    public_ingestion = monitor.public_ingestion(ingestion) if ingestion else None
    monitor.attach_diagnostics(public_ingestion, operations)
    return {"ingestion": public_ingestion, "operations": operations, "deviceView": device_view,
            "preview": description, "stopDisabled": True}


@app.get("/api/v1/collector-monitor/high-frequency")
def competitors(response: Response, demo: bool = False):
    response.headers["Cache-Control"] = "no-store"
    if not demo:
        return api_server._competitor_view()
    # Demo mode never reads production history or writes operator exclusions.
    return {**collector_competitors.grouped_stations({}), 'historyAvailable': False, 'checkedAt': int(time.time())}


@app.get("/api/v1/collector-monitor/outstanding-stations")
def outstanding_stations(response: Response, demo: bool = False,
                         platform: Optional[Literal["BAIDU", "AMAP"]] = Query(None),
                         q: str = Query("", max_length=128), page: int = Query(1, ge=1, le=100000),
                         page_size: int = Query(50, ge=1, le=100), days: Literal["1", "3"] = Query("1"),
                         reason: Optional[str] = Query(None), quality: Optional[str] = Query(None)):
    if not monitor.valid_list_filters(int(days), reason, quality):
        raise HTTPException(422, detail="INVALID_STATION_LIST_FILTERS")
    response.headers["Cache-Control"] = "no-store"
    ingestion = demo_receipts(int(time.time()))[0] if demo else live_ingestion()
    if ingestion is None:
        raise HTTPException(503, detail="MONITOR_STATION_LIST_UNAVAILABLE")
    try:
        return monitor.list_outstanding(ingestion, platform=platform, query=q, page=page, page_size=page_size, days=int(days), reason=reason, quality=quality)
    except ValueError:
        raise HTTPException(503, detail="MONITOR_STATION_LIST_UNAVAILABLE")


@app.get('/api/v1/collector-monitor/name-review')
def demo_name_review(demo: bool = False, changedOnly: bool = False):
    if not demo:
        return {'review': None}
    items = [{'before': a, 'mapName': b, 'platform': owner, 'effect': effect, 'status': 'CHANGED',
              'firstRecoveredAt': DEMO_REVIEW_STARTED_AT + 620 if effect == 'RECOVERED' else None, 'reason': '演示核名'}
             for a,b,owner,effect in [('物流园北门站', '物流园北门重卡充电站', 'BAIDU', 'RECOVERED'),
                                     ('广源路充电站', '广源路超充站', 'AMAP', 'RUNNING'),
                                     ('东区货运站', '东区货运充电站', 'BAIDU', 'NO_RECEIPT'),
                                     ('园区南站', '园区南门充电站', 'AMAP', 'WAITING')]]
    return {'review': {'jobId': 'a'*32, 'startedAt': DEMO_REVIEW_STARTED_AT, 'counts': {'CHANGED': 4}, 'running': False,
                       'interrupted': False, 'total': 4, 'items': items, 'matched': 4, 'page': 1, 'pages': 1, 'pageSize': 50}}


@app.get("/api/v1/collector-monitor/station-catalog")
def station_catalog(response: Response, catalog: Literal["tasks", "archive"], demo: bool = False,
                    page: int = Query(1, ge=1, le=100000), q: str = Query("", max_length=128)):
    response.headers["Cache-Control"] = "no-store"
    if not demo:
        try:
            return monitor.read_catalog_page(api_server._henan_mysql_conn, api_server.site_exploration_bridge.result_table,
                                             catalog, page, q)
        except pymysql.MySQLError:
            raise HTTPException(503, detail="STATION_CATALOG_UNAVAILABLE")
    size = monitor.CATALOG_PAGE_SIZE
    rows = [{"name": f"物流园演示充电站（{n:04d}）", "city": "郑州市", "district": "中牟县",
             "address": f"演示道路 {n} 号"} for n in range(1, DEMO_CATALOG_SIZES[catalog] + 1)]
    if q.strip():
        rows = [row for row in rows if q.strip() in " ".join(row.values())]
    pages = max(1, (len(rows) + size - 1) // size)
    page = min(page, pages)
    return {"total": len(rows), "pageSize": size, "page": page, "pages": pages,
            "items": rows[(page - 1) * size:page * size]}


if __name__ == "__main__":
    uvicorn.run(app, host="127.0.0.1", port=8811, access_log=False)
