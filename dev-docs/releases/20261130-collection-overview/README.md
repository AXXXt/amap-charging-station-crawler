# 采集总览与今日未入库名单更新

本次将“每日入库”和“本轮站点覆盖”合为“采集总览”，从今日实际去重站点数出发，同时呈现独立轮次耗时、跨端补采及可点击查看的未入库名单。部署本版本即可包含之前的每日统计更新，无需另传增量包。

源码仓库：AXXXt/amap-charging-station-crawler。
分支：codex/collector-monitor-device-control-20261125。
发布版本：以本次交接消息中的完整 commit 为准，避免使用之后发生变化的分支 HEAD。

## 用户可见变化

- 最上方突出今日已有新数据的去重站点数、正式站点总数和仍未入库站点数；同站多次入库只算一个站点，入库条数单独展示。
- 百度和高德分别显示今日覆盖、当前主任务轮次已用时、上一轮主任务结束用时及起止时间。两端各自开轮，不把不同起点的轮次相加为一个总进度。
- 跨端补采展示两个方向的今日实际入库站点数，以及待领取、采集中、今日失败的任务数；未结束的上一轮补采仍计入待办。补采入库已包含在今日站点数中，不再相加。
- 点击“今日尚无新数据”或各平台的“尚缺”进入站点名单页；显示站名、城市/地址、任务归属和最近入库时间，可筛选平台、搜索站名/城市/地址；默认每页 50 站，列表顶部和底部均显示当前页/总页数，可用上一页、下一页翻页，搜索覆盖全部未入库站点。
- 昨日完整一天的统计保留在同一模块的可展开明细中；原速度、趋势、设备启停和恢复日志继续可用。

## 统计口径

1. 依据数据库 received_at，按北京时间自然日统计；今日范围为零点至显示的截止时间，昨日为完整上一天。
2. 每日覆盖以当前正式站点名单按 source_key 去重。主任务和跨端补采均计入，开新轮不清零；跨端结果计回站点当前任务归属。
3. 名单与今日统计读取同一份缓存快照。新入库站点会从未入库名单移除；名单显示自己的截止时间，约 5 秒刷新，数据库统计最多缓存 25 秒，跨北京时间零点立即失效重算。
4. 两日均按当前正式名单核对，名单调整会重算昨日，属于采集监控统计，不替代冻结的历史日报。
5. 轮次耗时按主任务轮次的开始/结束时间计算，包含人工停采、设备休息等间隔。主任务轮次结束不代表全部站点都成功入库，补采可继续执行。
6. 今日补采入库单位为去重“站”，补采待办和失败单位为“单”。有数据但归属未核实、统计不可用时显示说明或“—”，不显示假零。
7. 名单接口沿用监控台登录鉴权和 no-store 策略，分页最多 100 条；总览响应不附带全量名单，避免每次刷新传输全部站点。

## 部署范围

适用于已上线新版采集监控台的环境，运行目录 /opt/amap-crawler。本次只更新以下五个运行文件：

- api_server.py（新增受保护的名单接口和跨零点缓存处理）
- collector_monitor.py（今日名单、轮次耗时与补采待办的只读统计）
- collector-monitor/index.html
- collector-monitor/monitor.js
- collector-monitor/monitor.css

原 station-dashboard Go 服务（8088）、/opt/evcs-station-dashboard/backend、日报定时任务、EVCS 接口/配置/数据库均按原方式运行。只重启采集 API 服务 amap-api（8800）。

本次无需更新手机 App、变更数据库结构、重建任务、调整正式名单或修改 Nginx。保留原 .env、字体文件、设备登记、密码配置及任务进度。若尚未部署带设备控制的新版监控台，先参考 [首次切换说明](../../collector-monitor-cutover.md) 核对依赖；不要仅覆盖旧版网页。

## 从远程仓库取得固定版本

生产目录可能是 scp 发布目录，不假设它本身是 Git checkout。先在临时目录取得交接 commit，再按文件清单更新。以下命令由部署同事在服务器执行，RELEASE_COMMIT 替换为交接消息给出的完整 commit：

```bash
set -e
RELEASE_COMMIT='<本次交接的完整commit>'
source_dir=$(mktemp -d /tmp/collector-overview-source.XXXXXX)
git clone --single-branch --branch codex/collector-monitor-device-control-20261125 \
  https://github.com/AXXXt/amap-charging-station-crawler.git "$source_dir"
git -C "$source_dir" checkout --detach "$RELEASE_COMMIT"
git -C "$source_dir" rev-parse HEAD
```


先只读对比这五个文件与生产现有版本。若生产有未提交修复，先合并保留后再发布，避免覆盖服务端其他修复。确认后备份和复制：

```bash
backup_dir="/opt/amap-crawler/backups/monitor-overview-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$backup_dir/collector-monitor"
cp -p /opt/amap-crawler/api_server.py /opt/amap-crawler/collector_monitor.py "$backup_dir/"
cp -p /opt/amap-crawler/collector-monitor/index.html \
  /opt/amap-crawler/collector-monitor/monitor.js \
  /opt/amap-crawler/collector-monitor/monitor.css "$backup_dir/collector-monitor/"

cp "$source_dir/api_server.py" "$source_dir/collector_monitor.py" /opt/amap-crawler/
cp "$source_dir/collector-monitor/index.html" \
  "$source_dir/collector-monitor/monitor.js" \
  "$source_dir/collector-monitor/monitor.css" /opt/amap-crawler/collector-monitor/
systemctl restart amap-api
systemctl is-active amap-api
```


## 验收与回退

- 登录后确认显示一个“采集总览”，今日去重入库数 + 今日未入库数 = 当前正式站点总数，百度/高德分项合计对应总计。
- 点击总未入库数字和各平台尚缺数字，核对名单总数、平台筛选、跨页站名搜索和翻页；每页最多 50 站，切换平台或搜索应回到第一页；接口不可用应给出失败提示，不能保留一份被当成实时的旧名单。
- 抽查一个主任务或跨端刚入库的站点，刷新后今日覆盖增加，名单移除；若该站今日已入库过，覆盖不重复增加。
- 核对两个平台的当前轮次及上一轮耗时；它们按各自轮次计时，人工停采包含在内。补采待领取/采集中包含上一轮未结束任务。
- 展开昨日明细，切换近 10/30/60 分钟，确认只改变速度口径，不清零今日覆盖；跨零点后日期、今日数字和名单共同更新。
- 确认原设备列表、趋势和日志正常；只读检查原日报与 EVCS 接口仍可用，不触发生成日报或设备停采。
- 需要回退时，将备份的五个运行文件恢复后重启 amap-api。不要恢复/删除数据库、重置任务或停止 station-dashboard。

## 本地验证

在不含生产 .env 或数据库配置的隔离副本通过 124 项后端检查；5 项已有网页设备控制测试通过；12 项真实浏览器交互检查覆盖总览、名单、过滤/搜索/翻页、跨端入库移除、失败/鉴权失效、跨零点与真实零状态。JavaScript 语法检查通过。

1440/768/390px 已检查，无横向溢出；界面自动检查 0 FAIL。预览中的站名、数量与时间均为明确标识的演示数据，不代表线上实时情况。生产部署由同事执行，本地修改和推送不会自动改变线上监控台。
