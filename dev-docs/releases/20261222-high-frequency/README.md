# 5 公里重卡竞品高频采集 · 部署与验收（2026-12-22）

**先部署采集 API 和监控台，再覆盖更新三端，最后由业务确认开采。** 两个仓库都使用 `codex/high-frequency-20261222`，不要只拉默认分支。以下步骤直接使用仓库源码，不依赖额外交接包。拉取代码不会启动采集。

## 一、获取两份源码

在新建的工作目录中执行，需有两个仓库的读取权限：

```sh
git clone --single-branch --branch codex/high-frequency-20261222 https://github.com/AXXXt/amap-charging-station-crawler.git
git clone --single-branch --branch codex/high-frequency-20261222 https://github.com/hjw-alt/collector-baidu.git
git -C amap-charging-station-crawler rev-parse HEAD
git -C collector-baidu rev-parse HEAD
```

核对并记录两个提交号。已有工作目录请先保存改动，推荐在独立目录检出，不要在生产目录直接切分支或重置。以下为**改动前**的基线，供差异比对，并非要部署的提交：

| 仓库 | 交付内容 | 改动前基线 |
| --- | --- | --- |
| `AXXXt/amap-charging-station-crawler` | 采集 API、监控台、高德、腾讯、5 公里候选名单及测试 | `ff5187da748c6409350d86f629e009789f45809b` |
| `hjw-alt/collector-baidu` | 百度采集 | `9ad539b12d62bc8be1ea49029ad90d22d4d27655` |

若现网有其他改动或缺少 12 月 21 日腾讯补采基线，先做差异合并并在测试环境回归。**不要整体覆盖或同步删除**，不要将 `.env`、签名私钥、数据库或手机凭据提交到仓库。

## 二、服务端与监控台一起发布

1. 在维护窗口记录设备原启停状态和正在执行的任务，确认安全升级时机。备份原服务文件、静态资源、配置、代理规则、MySQL 和 `MOBILE_DB_PATH` 指向的 SQLite。SQLite 使用一致性在线备份，不能只复制仍在写入的主文件。不要清库、重置批次或为部署点“全停”。
2. 确认原 MySQL 8 可用，`SITE_EXPLORATION_TASKS_ENABLED=1`、`HENAN_MYSQL_AUTHORITATIVE=1`，沿用原 MySQL 连接、手机注册认证、`COLLECTOR_MONITOR_KEY` 和不少于 32 字符的独立 `TENCENT_COLLECTOR_TOKEN`。凭据只通过原安全渠道配置；无需新增地图 Key。服务进程必须能读名单、读写 SQLite 及其所在目录、写入原站点结果及动态历史表。
3. **高频调度依赖同一台主机上同一个持久化 SQLite 文件。** 所有处理相关请求的 API 进程须指向同一 `MOBILE_DB_PATH`，不能使用多台机器各自的本地副本，也不要放到网络文件系统。若不满足，先调整部署拓扑。正常启动会在原 SQLite 自动创建 `hf_current`、`hf_outbox`、`collector_competitor_exclusion`，无需手工改 MySQL 表或导入站点 SQL。保留现有后台租约处理进程，用于推进超时和重试写入。
4. 合入以下文件（相对于 `amap-charging-station-crawler` 仓库根目录），保持目录层级、权限和所有者。独立托管静态资源时同步发布 HTML、JS、CSS 并清缓存。

```text
api_server.py
collector_competitors.py
high_frequency.py
collector_monitor.py
site_exploration_bridge.py
config/high_frequency_stations.json
collector-monitor/index.html
collector-monitor/monitor.js
collector-monitor/monitor.css
```

5. 核对 HTTPS 反代，以下为后端路径。手机服务根如带 `/collector` 前缀，按原规则去除该前缀后转发，保留请求方法、请求体、查询参数及鉴权头。不要缓存鉴权响应，不要对公网暴露内部端口。

| 方法与路径 | 用途 |
| --- | --- |
| `GET /api/v1/collector-monitor/high-frequency` | 读取名单和进度，保留 `X-Collector-Monitor-Key` |
| `POST /api/v1/collector-monitor/high-frequency/exclusion` | 删除或恢复单个关联，同上 |
| `POST /api/v1/tencent/high-frequency/{claim,renew,release,result}` | 腾讯高频的四个独立接口，保留 `Authorization` |
| 原手机注册、心跳、领取、任务操作和回传接口 | 高德、百度沿用原认证；任务标识允许以 `HF-` 开头的字符串，不要限制成数字 |

6. 示例检查与重启命令（按现场路径调整，逐步确认，任一检查失败就停止发布；如修改了 systemd 单元需先 `systemctl daemon-reload`）：

```sh
cd /opt/amap-crawler
/root/miniconda3/bin/python3 -m py_compile api_server.py collector_monitor.py collector_competitors.py high_frequency.py site_exploration_bridge.py
/root/miniconda3/bin/python3 -m json.tool config/high_frequency_stations.json >/dev/null
systemctl restart amap-api
systemctl is-active amap-api
curl -fsS http://127.0.0.1:8800/health
journalctl -u amap-api -n 60 --no-pager
```

7. 先只读验收：用原账号/密钥登录 `/station-dashboard#high-frequency`，检查“高频采集”、普通监控和设备页。未开启首轮时会展示可用的历史记录；只打开监控台不会启动高频任务。**不要在生产环境发送试探性的领取、删除、停止请求。**

## 三、从源码构建和升级手机（不要为验收擅自开采）

仓库不含 APK 和签名私钥。使用原授权构建环境和对应的签名，准备 JDK 17、Android SDK Platform 35、Python 3，设置 `JAVA_HOME`、`ANDROID_HOME`。下面的 PowerShell 示例在**两个仓库的共同上级目录**执行，复用百度仓库内的 Gradle 8.9 Wrapper，无须另装 Gradle。每步成功再继续；腾讯首次构建需要联网下载并校验依赖，离线方式见[腾讯构建说明](../../../tencent-android/README.md)。不要额外放入本地 `stations.json`。

```powershell
python -X utf8 .\amap-charging-station-crawler\tencent-android\prepare.py
.\collector-baidu\gradlew.bat -p .\collector-baidu :app:assembleDebug
.\collector-baidu\gradlew.bat -p .\amap-charging-station-crawler\android :app:assembleDebug
.\collector-baidu\gradlew.bat -p .\amap-charging-station-crawler\tencent-android\android :app:assembleDebug
```

每个 `-p` 指定的工程下，产物均为 `app/build/outputs/apk/debug/app-debug.apk`，请按下表区分。仅供内部授权设备使用。**新机器自动生成的 debug 签名通常不同，不能用它覆盖现场 APK。** 用 Android SDK Build Tools 的 `apksigner verify --print-certs <APK路径>` 检查签名，和现场版核对。签名不一致就停止安装，交给原签名负责人构建，不要将私钥放入 Git 或发到群里。

| 手机端 | 版本（versionCode） | 包名 | 按钮职责 |
| --- | --- | --- | --- |
| 高德 | 0.1.42.43（85） | `com.tigercode.evcollector` | 高德兜底 |
| 腾讯 | 0.2.2（4） | `com.tigercode.tencentcollector` | 腾讯补缺 |
| 百度 | 0.1.99（100） | `com.tigercode.bdcollector` | 百度首采、触发开轮 |

- 本次开发机验证的三个 APK 签名证书 SHA-256 均为 `a9c5b54e1cca545a5cfa0e11c6ecbb3df8e10007b58f8ecf0658f8cb9c1d7463`。本地已核对上一版包，**仍须比对现场设备**。先核目标手机和包，安排空闲窗口同签名覆盖安装，保留配置、设备身份、待上传数据和原启停状态。如签名不同、现场版本更高或数据有风险，停止升级，按现场签名流程重编；不要卸载清数据或强制降级。
- 每次维护高德或百度后，**实际拔掉 USB**，优先用已授权无线连接复核正确设备和 USB 已断开，再检查 Shizuku 进程仍运行、高德和百度均保持授权，且两个端在拔线后各产生了**新心跳，Shizuku 均为 `READY`**。若服务停止，恢复后重新验证；不能用旧心跳或插线检查替代，不得为了测试启动采集。记录拔线时间和两条心跳时间。无法实测时标记“待拔线验证”。
- 腾讯检查任务服务设置（原 HTTPS 服务根，不含 `/api/v1`）、专用令牌和无障碍服务。三端都需保持设备联网、时间正确，允许现有前台服务运行。未获业务确认时到此为止。

## 四、业务确认后开采与验收

1. 建议使用三台可独占前台的手机。同一台手机不要同时运行多个采集端；同机高德与百度即使均已安装和授权，也不要同时开采。确认所选手机无普通任务冲突。**先在高德、腾讯点“高频采集 · 5公里竞品”待命，再在百度点“高频采集”开轮。** 不要点普通采集或普通远程开始。腾讯首次连接保持助手在前台，进入地图后不要抢占地图前台。遇验证码按原流程人工处理。
2. 初始为 3 个自营站、9 条候选竞品，按禹州垚鑫重卡充电站 7、驻马店 G328 国道龙泉湖服务区 1、107 国道驻马店遂平服务区 1 分组。这是预置的 5 公里候选名单，不是自动发现新站。禹州“翰达/合一”“鑫创/南环路智能”疑似重复，暂保留待业务判断；金冠智充·鑫创重卡充电站的精确坐标未确认，按站名和行政区匹配，需重点核对。
3. 同一竞品按 POI 去重，每轮每端最多一次实际任务。百度先尝试；保留已采到的有效单项，失败或缺项时腾讯补缺，仍缺再交高德。两项齐全即停止转派；三端仍未补齐时显示部分或失败，不无限循环。空闲 0 枪有效，仅有总枪数无效。电桩状态每轮重采；分时电价可复用同端、北京时间当日且未满 6 小时的有效方案，标明复用；仅一个当前价不算分时电价，已明确确认的全天统一价可计入。
4. 每轮从实际开始计 30 分钟，包含补采；例如 09:00 开始、09:10 完成，最早 09:30 再开；若 09:36 才完成，则不再额外等待。上一轮未结束绝不并轮。由百度下一次有效高频轮询开轮，休息、网络或验证码会使实际时间后移。三端“在线”表示近 3 分钟连接过高频队列，不等同于正在采集。任务租约 5 分钟、可续至最多 15 分钟；无活跃任务的端若持续 3 分钟未响应，可跳到下一端。
5. 至少观察两轮：核对各端在线、轮号和倒计时、已处理与两项齐全数量、各字段来源和时间、缺项转派、正常等待不触发卡死告警。回传先持久化到 SQLite，再异步写原 MySQL 最新值和动态历史（`HF-` 任务标识）。检查“回传待入库”能回落至零，抽查历史并确认原站名、地址和坐标未被高频搜索别名或空值覆盖，不能仅凭页面有值判定写库成功。若持续积压，检查 `High frequency queue retry` 日志、MySQL 可用性和权限，保留 `hf_outbox`，不要清表。原普通采集应正常。
6. 确认不是竞品时，在对应自营站下点击“删除”并二次确认；只排除当前关联，已领的任务可完成一次，未领的不再派，不删历史、不影响普通采集或其他自营站。在“已删除”中可恢复，下一轮生效。测试删除与恢复请使用隔离环境，不要用生产名单试删。
7. 反馈：服务健康、三端版本、USB 断开和两端新心跳、三组数量、两轮实际起止时间、齐全/缺项、待入库数和异常情况。截图及日志请脱敏，不发送凭据。

## 五、暂停与回退

- 仅暂停高频时，先在百度端停高频以免再开新轮，再确认在途任务结束或释放，停止另外两端的高频模式。不要误点影响普通采集的全停。确认手机待上传和服务端待入库均清空，备份最新 SQLite；如有积压，先保留现场、排查和处理，不得删库。
- 必须回退时，按维护流程成组还原旧 API、监控台、代理和配置，移开本次新增的模块与名单文件，重启并复核健康、原监控和普通调度。保留新增 SQLite 表及已入库的有效数据，切勿用旧快照覆盖新数据。手机不要卸载或强降级，暂不使用新按钮；确需换回旧逻辑时由签名负责人提供更高版本号的兼容包，并重复拔线验收。

## 本地验证范围

Python 回归 293 项：279 通过，14 项需隔离 MySQL 环境而跳过。监控台脚本 14 项通过；离线浏览器检查 320–1440 像素布局及删除、刷新、恢复、只读/退出。三端 debug 构建和 APK 签名校验通过；高德、百度共 504 项 JVM 测试通过，腾讯工程无对应单测，已做构建及服务端协议模拟验证。未连接现场 MySQL 做联调，未实机验证地图、无线与拔线后的 Shizuku，未部署或启动真实采集。
