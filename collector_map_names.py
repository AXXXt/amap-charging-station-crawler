"""Resolve collector station names against the owning map's Web Service."""
import csv
from functools import lru_cache
import math
import os
from pathlib import Path
import re
import unicodedata

import requests


KEY_VARS = {"AMAP": "AMAP_API_KEY", "BAIDU": "BAIDU_MAP_AK"}
BAIDU = "https://api.map.baidu.com/place/v2/"
AMAP = "https://restapi.amap.com/v3/place/"


def configured(platform):
    return bool(os.environ.get(KEY_VARS[platform], "").strip())


@lru_cache(maxsize=1)
def baidu_uids():
    with (Path(__file__).parent / 'config' / 'collector-baidu-uids.csv').open(encoding='utf-8') as f:
        return {r['source_key']: r['baidu_uid'] for r in csv.DictReader(f)}


class MapFailure(Exception):
    """Operator-safe error; never surface a request URL containing the key."""


def fetch(platform, path, params):
    key = os.environ.get(KEY_VARS[platform], '').strip()
    if not key:
        raise MapFailure('服务端缺少地图 Key')
    url = (BAIDU if platform == 'BAIDU' else AMAP) + path
    try:
        response = requests.get(url, params={**params, ('ak' if platform == 'BAIDU' else 'key'): key},
                                timeout=(3, 6), allow_redirects=False)
        if response.status_code != 200:
            raise MapFailure(f'地图接口 HTTP {response.status_code}')
        data = response.json()
    except (requests.RequestException, ValueError):
        raise MapFailure('地图接口超时或响应异常') from None
    if not isinstance(data, dict):
        raise MapFailure('地图响应格式异常')
    status = str(data.get('status', ''))
    if platform == 'BAIDU' and path == 'detail' and status == '2' and str(data.get('message','')).lower() in {'not found', 'query is not supported'}:
        return {}
    if status != ('0' if platform == 'BAIDU' else '1'):
        code = str(data.get('infocode', status))
        raise MapFailure('地图接口返回错误' + (f'（{code}）' if code.isdigit() else ''))
    return data


def clean(value):
    if not isinstance(value, str):
        return ''
    return ''.join(c for c in unicodedata.normalize('NFKC', value).casefold() if c.isalnum())


def distance(row, poi, platform):
    try:
        if platform == 'BAIDU':
            loc = poi['location']
            lat, lng = float(loc['lat']), float(loc['lng'])
        else:
            lng, lat = map(float, poi['location'].split(','))
        a, b = float(row['latitude']), float(row['longitude'])
        if not all(math.isfinite(v) for v in (lat, lng, a, b)) or not (-90 <= a <= 90 and -90 <= lat <= 90 and -180 <= b <= 180 and -180 <= lng <= 180):
            return None
        return math.hypot((lat-a)*111320, (lng-b)*111320*math.cos(math.radians((a+lat)/2)))
    except (AttributeError, KeyError, ValueError, TypeError):
        return None


def area_matches(row, poi, platform):
    city, area = ('city', 'area') if platform == 'BAIDU' else ('cityname', 'adname')
    return all(not clean(row[a]) or not clean(poi.get(b)) or clean(row[a]) == clean(poi[b])
               for a,b in [('city', city), ('district', area)])


def decide_name(row, poi, reason):
    name = poi.get('name')
    if not isinstance(name, str) or not name.strip() or len(name.strip()) > 512 or any(ord(c)<32 for c in name):
        return 'REVIEW', '', '地图未提供有效站名'
    name = name.strip()
    if unicodedata.normalize('NFKC', name).strip() == unicodedata.normalize('NFKC', row['station_name']).strip():
        return 'UNCHANGED', name, reason
    detail_info = poi.get('detail_info')
    tag = detail_info.get('tag') if isinstance(detail_info, dict) else None
    category = ' '.join(str(value) for value in (poi.get('type'), tag) if value)
    if not any(word in name + category for word in ('充电', '超充', '换电', '补能', '液冷', '快充')):
        return 'REVIEW', name, '地图新名和类别无法确认是充换电站'
    return 'CHANGED', name, reason


def branch_token(name):
    text = unicodedata.normalize('NFKC', name)
    # A close coordinate and a shared word like “充电站” cannot identify a branch.
    text = text.split('(', 1)[-1]
    for word in ('暂停营业','内部专用','重卡','超级','汽车','充电站','充电','新能源','超充站','服务区'):
        text = text.replace(word, '')
    return clean(text)


def matching_branch_name(old_name, new_name):
    def distinctive_part(name):
        branch = re.search(r'\(([^()]*)\)', unicodedata.normalize('NFKC', name))
        if not branch:
            return ''
        text = branch_token(branch.group(1))
        for word in ('全天一口价', '一口价', '快充', '超充', '换电', '补能'):
            text = text.replace(word, '')
        return text.removesuffix('站')

    shorter, longer = sorted((distinctive_part(old_name), distinctive_part(new_name)), key=len)
    generic = {'停车场', '物流园', '预约', '专用', '东门', '西门', '南门', '北门'}
    return len(shorter) >= 2 and shorter not in generic and shorter in longer


def same_address(row, poi):
    def local(value):
        text = clean(value)
        province = poi.get('province') or poi.get('pname')
        for area in (province, row.get('city'), row.get('district')):
            if clean(area):
                text = text.removeprefix(clean(area))
        return text
    before, after = local(row.get('station_address')), local(poi.get('address'))
    return len(before) >= 5 and before == after


def nearby(row, platform, lookup):
    if row.get('latitude') is None or row.get('longitude') is None:
        return 'REVIEW', '', '缺少地图编号及定位坐标'
    lat,lng = row['latitude'],row['longitude']
    if platform == 'BAIDU':
        data = lookup(platform, 'search', {'query':'充电站','location':f'{lat},{lng}','coord_type':2,
                      'ret_coordtype':'gcj02ll','radius':180,'radius_limit':'true','scope':2,
                      'page_size':20,'page_num':0,'output':'json'})
        pois, total = data.get('results', []), data.get('total')
    else:
        data = lookup(platform, 'around', {'location':f'{lng:.6f},{lat:.6f}','types':'011100','radius':180,
                      'sortrule':'distance','extensions':'base','offset':20,'page':1})
        pois, total = data.get('pois', []), data.get('count')
    if not isinstance(pois, list) or not str(total).isdigit() or int(total) != len(pois):
        return 'REVIEW', '', '附近候选未完整返回'
    # Only a unique nearby charging POI with a matching detailed address and distinctive name qualifies.
    close = []
    for poi in pois:
        if not isinstance(poi,dict) or not isinstance(poi.get('name'),str):
            return 'REVIEW', '', '附近候选资料不完整'
        d = distance(row, poi, platform)
        if d is None:
            return 'REVIEW', '', '附近候选坐标无法核对'
        if d <= 120:
            close.append((poi,d))
    if len(close) != 1:
        return 'REVIEW', '', '附近有多个充电站' if close else '附近未查到可确认的充电站'
    poi, meters = close[0]
    original, found = branch_token(row['station_name']), branch_token(poi['name'])
    # An operator name or a shared street cannot distinguish east/west branches.
    same_branch = len(original) >= 3 and original == found
    if (meters > 80 or not area_matches(row,poi,platform) or not same_address(row,poi)
            or not poi.get('uid' if platform=='BAIDU' else 'id')
            or not any(t in poi['name'] for t in ('充电','超充','换电'))
            or not same_branch):
        return 'REVIEW', '', '附近候选的地址、坐标或分站名不足以确认同站'
    return decide_name(row,poi,'唯一近邻，坐标、详细地址及分站名一致')


def resolve(row, platform, lookup=fetch):
    poi_id = (row.get('amap_poi_id') or '').strip()
    if platform == 'BAIDU':
        uid = poi_id.lower().removeprefix('baidu-')
        if not re.fullmatch(r'[0-9a-fA-F]{24}', uid):
            uid = baidu_uids().get(row['source_key'])
        if not uid:
            return nearby(row,platform,lookup)
        data = lookup(platform, 'detail', {'uid':uid,'output':'json','scope':2,'ret_coordtype':'gcj02ll'})
        poi = data.get('result') or {}
        same_id = isinstance(poi, dict) and str(poi.get('uid', '')).lower() == uid.lower()
    else:
        poi_id = poi_id.upper()
        if not re.fullmatch(r'B[A-Z0-9]{9}', poi_id):
            return nearby(row,platform,lookup)
        data = lookup(platform,'detail',{'id':poi_id,'extensions':'base','output':'json'})
        pois = data.get('pois') or []
        poi = pois[0] if isinstance(pois,list) and len(pois)==1 and isinstance(pois[0],dict) else {}
        same_id = str(poi.get('id', '')).upper() == poi_id
    if not same_id:
        return 'REVIEW', '', '地图未返回原站点编号'
    meters = distance(row,poi,platform)
    if not area_matches(row,poi,platform) or (meters is not None and meters > 600):
        return 'REVIEW', '', '同编号的行政区或坐标与原站冲突'
    status, name, reason = decide_name(row, poi, '已核对原地图站点编号')
    if status != 'CHANGED':
        return status, name, reason
    if same_address(row, poi):
        return status, name, '原地图站点编号、详细地址一致'
    if matching_branch_name(row['station_name'], name):
        return status, name, '原地图站点编号一致，分站名保留相同识别词'
    return 'REVIEW', name, '详细地址无法确认且分站名缺少共同识别词，待人工核实'
