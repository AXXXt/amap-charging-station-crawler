# 2026-12-01 高德主任务与跨端补采交替领取

## 行为与范围

高德固定名单（AMAP_MIN240_647）的设备领取任务时，不再始终优先取百度转来的跨端补采。两类任务都可领取时，顺序为高德自己的主任务 → 跨端补采 → 主任务 → 跨端补采，按领取数量1:1轮换，初始先取主任务。主任务内部仍优先首次领取，再处理同端重试；这项顺序保持既有规则。

任一类没有立即可领取的任务（队列为空、任务正在执行、重试等待时间尚未到等），同一次请求立即尝试另一类，不让手机空等。两类均不可领时才返回空队列。成功领取后才推进轮换顺序，空轮询不会消耗轮次。这里的1:1是任务领取数量，不代表两类任务的采集耗时各占一半。

轮换状态按高德scope保存在MySQL新增小表 station_monitor_dispatch_turn。多台手机和多个API进程共用同一个顺序；服务重启及主任务换轮后继续沿用。状态行使用独占锁，任务租约与轮换状态在同一事务提交；异常时一起回滚。初始化表采用 CREATE TABLE IF NOT EXISTS，不清理、重建或重置已有任务。

百度的领取优先级不变。此前的“百度首次数据不完整直接跨端补采”和两端独立开轮规则都保留；跨端补采仍只有一次领取机会，结果校验规则不变。已在执行的租约继续运行，后续领取使用新规则。

## 发布内容

- 仓库：AXXXt/amap-charging-station-crawler
- 分支：codex/collector-monitor-device-control-20261125
- 运行文件：monitor_scheduler.py
- 服务目录：/opt/amap-crawler
- 服务名称：amap-api

本次服务端文件包含上一版“百度首次数据不完整直接跨端补采”，可随本版一并更新。手机无需重新安装。保留百度1080/高德138正式名单、现有任务进度、历史数据、设备登记和.env。原 station-dashboard 日报、8088 Go服务、EVCS及监控台网页均不发布、不调整。

## 部署

按本次交接的完整提交号取代码，不直接以持续更新的分支头代替交接版本。先比对生产差异，保留生产额外修复，再覆盖唯一运行文件。

~~~bash
set -e
RELEASE_COMMIT='<本次交接的完整提交号>'
source_dir=$(mktemp -d /tmp/amap-alternating-dispatch.XXXXXX)
git clone --single-branch --branch codex/collector-monitor-device-control-20261125 \
  https://github.com/AXXXt/amap-charging-station-crawler.git "$source_dir"
git -C "$source_dir" checkout --detach "$RELEASE_COMMIT"
git -C "$source_dir" rev-parse HEAD
diff -u /opt/amap-crawler/monitor_scheduler.py "$source_dir/monitor_scheduler.py" || test "$?" = 1
~~~

完成差异核对并保留生产额外修复后：

~~~bash
set -e
backup_dir="/opt/amap-crawler/backups/amap-alternating-dispatch-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$backup_dir"
cp -p /opt/amap-crawler/monitor_scheduler.py "$backup_dir/monitor_scheduler.py"
cp "$source_dir/monitor_scheduler.py" /opt/amap-crawler/monitor_scheduler.py
systemctl restart amap-api
systemctl is-active amap-api
journalctl -u amap-api -n 50 --no-pager
~~~

调度初始化自动建轮换状态表，沿用现有应用数据库权限。无需人工改任务状态、重建批次、清表或重置进度。服务重启会短暂影响采集API。

## 部署后只读验收

1. 回传实际部署提交号、服务启动结果及日志中的数据库建表/领取错误（若有）。本地推送不代表生产已更新。
2. 两类任务都可领取时，按服务实际领取日志核对高德主任务与跨端补采交替出现；多设备共用该顺序。结果完成顺序可能因任务耗时不同而不同，不能用完成顺序判断领取是否交替。
3. 有一类不可领时，另一类应继续领取；不要为验收清空生产队列、修改 available_at 或手动停止设备。
4. 观察高德138个正式站点的领取数、今日入库覆盖是否开始增长，同时跨端补采继续推进。入库覆盖与分时电价/电桩状态完整性分别统计。
5. 任务进度与租约保持，百度数据不完整直接跨端、独立开轮及原日报/EVCS服务正常。

## 本地验证

~~~bash
python -m unittest test_monitor_claim_fairness test_cross_platform_monitor test_monitor_retry_limit test_mobile_dispatch test_fleet_control test_daily_tariff_policy test_site_exploration_bridge -q
python -m py_compile monitor_scheduler.py test_cross_platform_monitor.py test_monitor_claim_fairness.py
~~~

107项相关测试通过，其中12项为本次新增。测试使用离线SQLite状态数据库，适配MySQL占位符、锁定及upsert语法；覆盖跨设备轮换、8个并发领取无重复、忙碌/延迟/空队列回退、无主任务批次仍可领取补采、跨轮次与有限批次、两类领取失败的事务回滚，以及百度原优先级。测试不连接生产。生产MySQL的锁行为和实际吞吐仍需部署后观察。

## 回退

恢复备份的 monitor_scheduler.py 并重启 amap-api。新增轮换表可保留，旧版不会使用；不回滚已经领取的租约、不改任务或入库历史。

## 可转发给部署同事

请部署采集后端“高德主任务与跨端补采交替领取”这版，仓库 AXXXt/amap-charging-station-crawler，分支 codex/collector-monitor-device-control-20261125，以交接完整提交号为准。比对并保留生产额外修复后，仅更新 /opt/amap-crawler/monitor_scheduler.py，备份后重启 amap-api。高德主任务和百度转来的补采按1:1交替领取，一类暂时没有可领任务就立即取另一类；轮换状态自动建表保存，多设备共用。上一版“百度数据不完整直接跨端”一并保留。手机无需更新，保留1080/138名单、任务进度及数据；原 station-dashboard 日报、8088服务和EVCS不动。部署后回传实际提交号与服务启动结果，并观察后续领取是否交替。
