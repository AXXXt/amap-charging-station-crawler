# 固定站点统一首采与高频间隔 · 2026-12-25 部署交接

**两个仓库都取 `codex/fixed-chain-20261225`。先识别控制库，再选下方 A 或 B，不能两套都上。** 本次不切库、不重置批次、不增加智能采集。保留设备原来的启停状态，不要为了部署点开采或全停。

- [采集 API、监控台、高德、腾讯](https://github.com/AXXXt/amap-charging-station-crawler/tree/codex/fixed-chain-20261225)：高德 `0.1.42.46`（88），腾讯 `0.2.14`（16）。
- [百度](https://github.com/hjw-alt/collector-baidu/tree/codex/fixed-chain-20261225)：`0.1.102`（103）。

## 1. 上线前

1. 记录现网代码版本、任务和设备状态，备份 API、静态页、配置、数据库及手机安装包。SQLite 用一致性备份。用新的发布目录准备代码，保留原认证、结果库连接、代理路径、名单和配置，不覆盖 `.env`。不要只凭业务库为 MySQL 就判断控制库类型。
2. 确认 `SITE_EXPLORATION_TASKS_ENABLED=1`、`HENAN_MYSQL_AUTHORITATIVE=1`，结果桥接可用，保留原 `COLLECTOR_MONITOR_KEY`、独立的 `TENCENT_COLLECTOR_TOKEN`（至少 32 字符）及原手机凭据。腾讯队列扫描约每 20 秒运行，缺配置或无腾讯端接单时**不会直接跳到高德**。
3. 核对 `config/priority_station_scopes.json` 原百度 1,080 站和原高德 138 站的 1,218 条站点档案在结果库中完整可用。保留两组原始配置，服务端合并；不要自行清空高德组。缺档案时新建批次会回滚，先补齐档案再重试。

## 2. 选择一种服务端更新方式

### A. SQLite 控制库 + MySQL 业务库

特征：线上 `high_frequency.py` 读写 `hf_current.state`，控制库使用 `MOBILE_DB_PATH`。使用上述主仓分支的服务端和监控台，不应用 B 的补丁。以 `c2bc72d` 为基线，已合入 `1f4dbfd` 高频历史与报告。若按文件发布，以下文件须成套更新；已有定制请先在待发布副本上合并。所有 API 实例继续共享原单机持久化控制库，不能各自新建空库。

```text
api_server.py
collector_diagnostics.py
collector_monitor.py
collector_name_review.py
cross_platform_monitor.py
high_frequency.py
high_frequency_history.py
high_frequency_report.py
monitor_scheduler.py
priority_station_scopes.py
site_exploration_bridge.py
tencent_recovery.py
collector-monitor/index.html
collector-monitor/monitor.js
collector-monitor/monitor.css
```

### B. 已迁移全 MySQL（含控制库）

特征：线上 `high_frequency.py` 读写 `collector_runtime.hf_state`，已有 MySQL 控制库适配及高频历史、报告模块。**只把本目录的 [mysql-runtime.patch](mysql-runtime.patch) 应用到现网同版本的干净发布副本，不要直接切主仓服务端分支或覆盖控制库适配层。** 补丁含本次 10 个服务端文件和 3 个静态文件的增量，不含配置、建库脚本和手机源码。手机仍用上面两个仓库的分支构建。

在全 MySQL 待发布副本的仓库根目录逐条运行（换成补丁实际绝对路径）：

```sh
git apply --check /path/to/mysql-runtime.patch
# 仅在上一条成功且确认基线一致后执行
git apply /path/to/mysql-runtime.patch
git diff --check
git diff --stat
```

检查不通过、控制库类型不明或依赖不齐时停止，先核对版本并人工合并，不强制套用。无需导入 SQL、跑迁移或重建控制库。

## 3. 发布及验收

1. 在维护窗口统一切换并重启所有 API 实例和相关后台进程，不混跑两版调度。同步更新独立托管的 `collector-monitor` HTML、JS、CSS，刷新缓存。确认无腾讯队列或数据库报错。
2. 先在空闲机核对序列号、签名和版本，按原签名构建并覆盖安装，不卸载、不清数据。高德用主仓 `android` 工程，百度用独立仓库；腾讯先在主仓执行 `python -X utf8 tencent-android/prepare.py`，然后构建 `tencent-android/android`，详见[腾讯说明](../../../tencent-android/README.md)。保留原权限和地址，核对腾讯无障碍服务、令牌。同一手机同一时间只运行一个采集端。
3. **实际拔掉 USB 线后**，优先用已授权的无线连接确认目标手机 USB 已断、Shizuku 进程仍在、高德和百度均获授权；监控台核对两端拔线后各有新的 `Shizuku=READY` 心跳。异常先恢复再复查，不开采代替验证；未实测标记待验证。
4. 监控台「高频采集」当前轮可保存 1–1440 的整数分钟，未设置时默认 10 分钟。保存后刷新应一致，历史轮只读；不启动已停设备，也不更改固定采集。计时从本轮开始算，未结束不重叠；超时后等本轮结束，由下一次百度高频请求开新轮。线上不要为验收随意修改在用间隔。
5. 固定与高频各自手动启动，无智能入口或自动切换。固定的旧两组未领主任务改由百度收尾，已领任务保留，旧批次结束后自动归档为 `DRAINED`，再建百度 1,218 站统一批次。监控台过渡期显示旧分区是正常现象。名单外采集不变。
6. 由业务方确认开采后观察：固定主任务全部给百度，已有结果先保存；缺电价或枪位才派腾讯，腾讯回传后仍缺才派高德一次。腾讯和高德等待时不主动打开地图。检查监控台首采、补采、兜底进度及入库结果，已齐项不重复派发。无需为验证擅自开采。

## 4. 回退

发现异常先保留日志和快照，隔离异常实例。若尚未产生新调度数据，可回退成套 API 与静态资源。若已归档旧分区、生成统一批次或产生新链路补采，**不要直接启用旧调度或覆盖数据库**；先核对新旧轮次、在途租约及已入库结果，安排兼容修复或一致性恢复，避免重复采集和丢失新数据。
