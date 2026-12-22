"""Curated 5 km competitors. Operator exclusions belong to a pair, never a POI globally."""
from contextlib import closing
import json
from pathlib import Path
import sqlite3
import time

import pymysql
from pydantic import BaseModel, Field, StrictBool

from site_exploration_bridge import quote_identifier, station_source_key
import tencent_recovery


CONFIG = Path(__file__).resolve().parent / 'config' / 'high_frequency_stations.json'


class Exclusion(BaseModel):
    centerId: str = Field(min_length=1, max_length=64)
    poiId: str = Field(min_length=1, max_length=64)
    excluded: StrictBool


def init_schema(conn):
    conn.execute('''CREATE TABLE IF NOT EXISTS collector_competitor_exclusion (
        center_id TEXT NOT NULL, poi_id TEXT NOT NULL, removed_at INTEGER NOT NULL,
        PRIMARY KEY (center_id, poi_id)
    )''')


def set_exclusion(conn, change, on_change=None):
    pair = (change.centerId, change.poiId)
    # Only canonical IDs in this group can be edited. An alias is not another row.
    config = json.loads(CONFIG.read_text(encoding='utf-8'))
    if not any((center['id'], station['poiId']) == pair
               for center in config['centers'] for station in center['competitors']):
        return False
    with conn:
        if change.excluded:
            conn.execute('''INSERT INTO collector_competitor_exclusion (center_id, poi_id, removed_at)
                            VALUES (?, ?, ?) ON CONFLICT(center_id, poi_id) DO NOTHING''',
                         (*pair, int(time.time())))
        else:
            conn.execute('DELETE FROM collector_competitor_exclusion WHERE center_id=? AND poi_id=?', pair)
        if on_change:
            on_change(conn, int(time.time()))
    return True


def roster(db_path):
    # Read the operator's exclusions even when snapshot history is offline. Never
    # fall back to the full seed list on a failed SQLite read.
    uri = Path(db_path).resolve().as_uri() + '?mode=ro'
    with closing(sqlite3.connect(uri, uri=True, timeout=5)) as conn:
        removed = {(center, poi): stamp for center, poi, stamp in conn.execute(
            'SELECT center_id, poi_id, removed_at FROM collector_competitor_exclusion')}
    return grouped_stations(removed)


def grouped_stations(removed):
    config = json.loads(CONFIG.read_text(encoding='utf-8'))
    for center in config['centers']:
        stations = center['competitors']
        center['competitors'], center['excluded'] = [], []
        for station in stations:
            stamp = removed.get((center['id'], station['poiId']))
            if stamp is None:
                center['competitors'].append(station)
            else:
                center['excluded'].append({**station, 'removedAt': stamp})
    return config


def source_keys(station):
    return [station_source_key(poi) for poi in (station['poiId'], *station.get('aliases', []))]


def read_latest(connect, history_table, keys):
    if not keys:
        return {}
    table = quote_identifier(history_table, 'dynamic history table')
    # One indexed lookup per source key; do not scan all rounds or use the
    # latest-value table, which may carry over fields from older observations.
    lookup = f'''(SELECT h.id, h.source_key, h.task_id, h.captured_at, h.collection_source,
                         {tencent_recovery.FIELDS}
                    FROM {table} h WHERE h.source_key=%s
                   ORDER BY h.captured_at DESC, h.id DESC LIMIT 1)'''
    sql = f'''SELECT latest.*, b.scope_key, s.target_scope_key
              FROM ({' UNION ALL '.join([lookup] * len(keys))}) latest
              LEFT JOIN station_monitor_task t ON t.local_task_id=latest.task_id AND t.source_key=latest.source_key
              LEFT JOIN station_monitor_batch b ON b.id=t.batch_id
              LEFT JOIN station_monitor_supplement_task s ON s.local_task_id=latest.task_id'''
    with closing(connect()) as conn, conn.cursor() as cursor:
        cursor.execute(sql, tuple(keys))
        return {row['source_key']: row for row in cursor.fetchall()}


def latest_snapshot(station, rows):
    row = max((rows[key] for key in source_keys(station) if key in rows),
              key=lambda item: (item['captured_at'], item['id']), default=None)
    if row is None:
        return None
    flags = tencent_recovery.observed(row)
    scope = row.get('target_scope_key') or row.get('scope_key') or ''
    # A cached tariff's platform is not necessarily the collector of this snapshot.
    platform = 'TENCENT' if row['collection_source'] == 'TENCENT' else scope.partition('_')[0]
    if str(row.get('task_id') or '').startswith('HF-'):
        platform = row['task_id'].split('-')[1]
    return {
        'capturedAt': row['captured_at'],
        'platform': platform if platform in ('BAIDU', 'AMAP', 'TENCENT') else None,
        'hasTariff': bool(flags & tencent_recovery.TARIFF),
        'idle': row['pile_idle'] if flags & tencent_recovery.PILES else None,
        'total': row['pile_total'] if flags & tencent_recovery.PILES else None,
    }


def monitor_view(db_path, connect, history_table):
    data = roster(db_path)
    stations = [s for c in data['centers'] for s in c['competitors']]
    keys = sorted({key for s in stations for key in source_keys(s)})
    try:
        rows = read_latest(connect, history_table, keys) if connect else None
    except pymysql.MySQLError:
        rows = None
    for station in stations:
        station['snapshot'] = latest_snapshot(station, rows) if rows is not None else None
    return {**data, 'historyAvailable': rows is not None, 'checkedAt': int(time.time())}
