# 2026-12-01 百度数据不完整直接跨端补采

## 结果与范围

百度固定名单主任务首次上报后，如果本任务的入库记录没有满足有效电价和完整电桩状态的要求，结束百度侧本次主任务，直接生成现有的一次性高德补采任务，省掉百度侧的数据不完整重试。已有的部分数据保留；结束主任务不代表采到了完整数据，结果摘要明确记录 `effectiveResult=false` 和 `samePlatformRetrySkipped=NO_VALID_RESULT`。

这次只修改 `NO_VALID_RESULT_RETRY` 这一类调度。百度 `NO_MATCH` 仍允许一次本端重试，执行故障继续沿用原失败重试处理；高德主任务、双向一次性补采及独立开轮按既有规则运行。有效数据的校验标准没有放宽。

升级后，采集调度初始化会检查百度当前轮已排队但尚未领取的同类重试。仅同时满足以下条件才会跳过：批次处于 ACTIVE、scope 为 BAIDU_MIN240_499、当前轮、PENDING、attempt=1、last_error 和 progress 中的原始重试原因均为 NO_VALID_RESULT_RETRY。处理时重新核对本任务入库数据；若已有有效数据则直接完成，否则直接创建高德补采。处理与补采入队在同一事务中，重复初始化不会重复计数或生成补采。正在执行的租约、人工释放的任务及其他失败原因不在此处理范围。

## 发布内容

仓库：AXXXt/amap-charging-station-crawler

分支：codex/collector-monitor-device-control-20261125

唯一需要覆盖的运行文件：`monitor_scheduler.py`。测试文件和本说明随提交交付。

这是服务端调度规则，现有手机 App 可直接使用，手机安装更新不能代替后端发布。原 station-dashboard 日报、8088 Go 服务、EVCS 及监控台网页不需要发布。本次不重建批次、不调整百度1080/高德138名单，不删除历史数据。

## 部署

在已具备跨端补采、正式名单和独立开轮功能的现有采集服务环境中发布。既有目录 `/opt/amap-crawler`、systemd 服务 `amap-api`；如环境已迁移，以实际配置为准。

由部署同事在服务器取得交接提交，RELEASE_COMMIT 使用本次交接的完整提交号。先对比生产文件，保留生产额外修复，再备份并覆盖这一个文件：

```bash
set -e
RELEASE_COMMIT='<交接提供的完整提交号>'
source_dir=$(mktemp -d /tmp/baidu-no-incomplete-retry.XXXXXX)
git clone --single-branch --branch codex/collector-monitor-device-control-20261125 \
  https://github.com/AXXXt/amap-charging-station-crawler.git "$source_dir"
git -C "$source_dir" checkout --detach "$RELEASE_COMMIT"
git -C "$source_dir" rev-parse HEAD

diff -u /opt/amap-crawler/monitor_scheduler.py "$source_dir/monitor_scheduler.py" || test "$?" = 1
```

确认生产差异并保留现有修复后：

```bash
set -e
backup_dir="/opt/amap-crawler/backups/baidu-no-incomplete-retry-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$backup_dir"
cp -p /opt/amap-crawler/monitor_scheduler.py "$backup_dir/monitor_scheduler.py"
cp "$source_dir/monitor_scheduler.py" /opt/amap-crawler/monitor_scheduler.py
systemctl restart amap-api
systemctl is-active amap-api
journalctl -u amap-api -n 50 --no-pager
```

保留现有 .env、data、设备登记、任务进度和所有日报/EVCS 配置。运行文件只覆盖上述一个；不要整目录覆盖，也不要以新名单重建任务。重启会短暂影响采集 API。

## 验收

- 百度首次数据不完整：主任务 attempt 保持1，结果摘要有 effectiveResult=false、samePlatformRetrySkipped=NO_VALID_RESULT 和 crossPlatformTaskId；同一 origin_task_id 只有一条目标为高德的补采。
- 百度未匹配或页面执行异常：首次仍可重新排队；高德的首次无有效结果仍按原规则允许本端重试。
- 当前轮尚未领取的 NO_VALID_RESULT_RETRY 按条件处理，处理中不增加 attempt；其余 PENDING、LEASED、RUNNING 任务继续原有处理。
- 抽查一条部分入库历史仍在，确认正式名单、今日覆盖统计、跨端领取及旧日报服务正常。
- 原有客户端自然领取即可生效；无需更新 APK，也不要为验收手动重置生产任务。

## 本地验证

- python -m unittest test_cross_platform_monitor test_monitor_retry_limit test_mobile_dispatch test_fleet_control test_daily_tariff_policy test_site_exploration_bridge -q：95项通过。
- Python语法检查和 git diff --check 通过。
- 本地验证及推送不代表已完成生产部署。

## 回退

将备份的 monitor_scheduler.py 恢复到运行目录后重启 amap-api。代码回退恢复后续任务的旧策略，已经结束的主任务和已经生成的跨端补采保留现状，不回滚数据库或重置轮次。

## 可转发给部署同事

请部署采集后端“百度数据不完整直接跨端补采”这版。仓库 AXXXt/amap-charging-station-crawler，分支 codex/collector-monitor-device-control-20261125，以本次交接提交号为准。按本文仅更新 /opt/amap-crawler/monitor_scheduler.py，备份后重启 amap-api。百度首次数据不完整跳过本端重试，直接交给高德补采，当前轮尚未领取的同类重试也会自动处理；未匹配和页面异常仍按原规则重试。手机无需重装。保留任务进度、历史数据和百度1080/高德138名单；原 station-dashboard 日报和 EVCS 服务不动。部署完成后回传实际提交号和服务启动结果。
