# 采集设备远程重新启动（2026-12-14）

## 功能与版本

采集监控台「采集设备 → 设备操作」新增「重新启动」。服务端先释放所选客户端的任务并退还本次占用的尝试次数，手机停止原采集引擎，通过 Shizuku 强制停止对应地图并核验无残留进程，再打开地图、按原采集模式恢复。重启期间禁止领取新任务，直到手机确认 APPLIED；失败会保留停止状态并显示原因，可排查后重新发送指令。

只作用于所选客户端，不执行全部停止。保留名单外采集、本地队列等原模式。旧版 App 的按钮不可用，需先升级。Shizuku 已运行且已授权、无障碍已开启、屏幕可操作及地图可正常启动是执行前提。

- 服务端、监控台与高德：`AXXXt/amap-charging-station-crawler`，分支 `codex/collector-monitor-device-control-20261125`；高德 App **0.1.42.33 / versionCode 75**。
- 百度：`hjw-alt/collector-baidu`，分支 `codex/baidu-unified-release-20261204`；百度 App **0.1.88 / versionCode 89**。包含此前 0.1.86 的升级弹窗处理与恢复诊断修复，以及本次真机发现的主线程等待修复。

## 给部署同事

先部署服务端和网页，再覆盖安装两端新版 App。当前连接测试手机已安装以上版本；其他采集手机也需要升级。

1. 获取以上两条分支的交接提交。线上若不是 Git 检出目录，可在独立目录拉取，再同步到现有 `/opt/amap-crawler`。
2. 在现有服务目录备份后，按相对路径更新本次六个运行文件：`api_server.py`、`device_control.py`、`fleet_control.py`、`collector_monitor.py`、`collector-monitor/monitor.js`、`collector-monitor/monitor.css`。网页如由另一个静态目录提供，也同步该目录对应的 JS/CSS。
3. 本分支已合入 `e69e6a9` 的名单外设备与全天统一电价兼容修复，服务端同时同步当前版本的 `nonformal_collection.py`。若服务器尚未部署 12 月 9 日的名单外与电桩详情功能，一并按 `dev-docs/releases/20261209-nonformal-pile-details/README.md` 补齐依赖；更早的监控台依赖见 `dev-docs/collector-monitor-cutover.md`。不要从过旧版本只替换 API 文件。
4. 保留 `.env`、设备登记 SQLite、`collector-monitor-devices.json`、地图 Key、正式名单配置、MySQL、任务及历史数据。无需新增 Python 依赖、清库或重置批次；启动时沿用现有数据库初始化。
5. 用现有 Python 环境检查并仅重启 `amap-api`：

   ```sh
   cd /opt/amap-crawler
   /root/miniconda3/bin/python3 -m py_compile api_server.py device_control.py fleet_control.py collector_monitor.py nonformal_collection.py
   systemctl restart amap-api
   systemctl is-active amap-api
   curl -fsS http://127.0.0.1:8800/health
   journalctl -u amap-api -n 80 --no-pager
   ```

6. 在高德仓库 `android/` 下、百度仓库根目录分别构建 `:app:assembleDebug`，或按现有签名流程构建正式 APK。覆盖安装时沿用原签名，不要卸载后重装；保留服务端地址、设备身份和采集模式。版本可分别在 `android/app/build.gradle.kts`、`app/build.gradle.kts` 核对。
7. 刷新监控台，等待新版 App 登记能力后，选一台设备点「重新启动」：应显示等待设备执行，随后显示已执行；手机原地图进程被关闭并重新打开、任务被释放、按原模式恢复领取任务。Shizuku 未授权等失败应显示原因并保持停止。健康检查通过只说明服务启动，仍需做这一步端到端验收。

原 station-dashboard Go 服务（8088）、日报定时任务及 EVCS 按原配置运行。本次功能无需修改 Nginx。若要回退，使用本次备份的六个运行文件作为一组回退并重启 `amap-api`；保留所有业务数据和配置。

## 补采任务释放修复

“重新启动”（`RESTART`）会将所选客户端正在执行的跨端补采退回原补采队列，退还本次领取次数，清除旧租约及本次执行结果。保留原补采任务编号、原轮次、目标平台、进度和入库历史；不创建反向补采。重复释放不会再次退还次数，已完成、已失败及其他设备的任务不变。

单机“停止”（`STOP`）及“全部停止”仍沿用原规则：正在执行的一次性跨端补采结束为失败，不退还领取次数。

已部署本功能的服务端只需备份并同步 `api_server.py`、`device_control.py`、`fleet_control.py` 三个文件，再仅重启 `amap-api`。保留配置、数据库、设备登记和任务进度；不改表，不批量恢复过去已失败的任务。本轮服务端修复无需升级手机或发送设备指令；真机重启验收另行安排。

补丁新增 9 项回归，覆盖重新领取原补采、次数退还、重复释放、设备及终态隔离、单机停止和全停兼容。完整隔离 Python 回归 210 项通过，1 项需独立 MySQL 的测试跳过；网页 8 项通过。同时补齐原电价缓存测试 mock 中的 `restartPending` 字段，未采用运行器临时兼容。

## 原功能验证范围

- 服务端相关 **124 项测试通过**，覆盖定向任务释放、尝试次数退还、重复请求幂等、释放未完成时阻止执行、旧版能力检查、重启失败停机及全停/单机停止覆盖关系。
- 两端 Android 的 App/core 单元测试和 Debug APK 构建通过；网页 **8 项测试通过**，在 1440、768、390 宽度检查按钮与布局。
- 连接 Redmi K60，使用隔离测试服务、独立 SQLite 任务和实际手机指令验证：两端 Shizuku 关闭地图后进程 PID 改变，旧任务回到 PENDING 且 attempt 退回 0，手机回执 APPLIED，原采集模式保持，并再次发送实际领任务请求。
- 测试未访问生产任务队列或写入生产站点；完成后恢复手机原服务地址、身份、采集模式和无障碍配置，并停止采集。尚未部署生产，线上真实站点入库由部署后验收。
