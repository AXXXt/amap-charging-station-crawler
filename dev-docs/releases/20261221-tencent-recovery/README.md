# 高德、百度跨端结束后转腾讯补采 · 2026-12-21

本次需要发布**采集 API 和监控台**，另行安排高德采集更新。腾讯手机端为手动启动，不会因部署而自动开始采集。百度沿用原版。

## 派单和入库规则

1. 只看正式任务 `AMAP_MIN240_647`、`BAIDU_MIN240_499`，不按本地站表全量派发。高德、百度先上传有效单项，再按各自现有的本端重试与跨端规则执行。不新增跨端条件，不改变跨端顺序和次数。
2. 主任务未终结不派。若已有高德→百度或百度→高德跨端单，待领、已领、执行中均不派；等跨端成功或失败再判断。若原策略不产生跨端单，则主任务终结后直接判断。
3. 按原站点标识和本次主任务、跨端任务的**原始入库快照**判断，不把最新表沿用的上轮数据当本轮成果。只有实时价不等于分时价；明确确认的统一价可计入。空闲 0 / 总枪数 8 有效，仅有总数不算状态。任务标记为失败也保留已落库的有效单项。

| 两端结果合并后 | 腾讯任务 |
| --- | --- |
| 两项齐全，包括两端各采到一项 | 不派发 |
| 只有分时电价 | 只补电桩状态 |
| 只有电桩状态 | 只补分时电价 |
| 都没有，包括跨端仍未匹配或失败且无可用数据 | 两项都补 |

4. 同站至多一条活动腾讯任务。领取和回传时再查缺项，期间出现未结束的跨端单会等待；其他端已补齐则关闭，无需腾讯覆盖。腾讯只写请求范围内且通过校验的项，留存真实历史与腾讯命中名，不改原站名、地址。腾讯端未命中或仅补到一项会显示失败或部分补齐，不无限重发。断网、停止等未交单的租约可释放或到期重派（租约 300 秒）。
5. 启用后后台约每 20 秒扫描一次。首次从活动批次当前轮开始，也会跟进启用时未结束的早期跨端单；不把所有历史失败倒入队列。后续依据持久化游标追踪跨轮跨端任务。监控台展示所有待领、进行中及北京时间当天结束的腾讯单，异名显示在原名下。腾讯入库计入归属站点覆盖，不计入高德、百度采集速度。原始快照分开保留，两端各得一项在原质量统计中可能显示为分次采齐。

## 发布步骤（交给部署同事）

1. 仓库 `AXXXt/amap-charging-station-crawler`，新分支 `codex/tencent-task-recovery-20261221`，基于 `codex/collector-monitor-device-control-20261125` 的 `b251e47993f7edfed0fa3e1c9f604a712a971c72`。在临时目录检出交接消息中的提交，核对 `git rev-parse HEAD`。如现网不在该基线，先合并现场差异，保留环境配置、权限和现有的 `collector_diagnostics.py`、`daily_tariff_policy.py`、`cross_platform_monitor.py` 等依赖。不要用整个源码目录覆盖生产目录。
2. 在维护窗口备份以下文件、环境和代理配置；按现有流程备份 MySQL 及 `MOBILE_DB_PATH` 指向的 SQLite（在线备份）。同步下列五个服务端文件和三个静态文件到现有采集服务目录，保持相对路径。若静态资源由代理单独托管，同步替换并刷新缓存。

```text
api_server.py
collector_monitor.py
monitor_scheduler.py
site_exploration_bridge.py
tencent_recovery.py
collector-monitor/index.html
collector-monitor/monitor.js
collector-monitor/monitor.css
```

3. 确认使用原正式 MySQL 8 配置、`SITE_EXPLORATION_TASKS_ENABLED=1`、`HENAN_MYSQL_AUTHORITATIVE=1`。服务账号需能建表、读写队列和结果，支持 `GET_LOCK` 及 `FOR UPDATE SKIP LOCKED`。启动后自动创建 `station_monitor_tencent_task`、`station_monitor_tencent_cursor`，无需手动迁移、清库或改原任务状态。
4. 在 `amap-api` 的受保护环境配置中新增 `TENCENT_COLLECTOR_TOKEN`，使用独立随机值（例如在安全终端生成 `openssl rand -hex 32`），各 API 实例一致。凭据仅通过安全渠道交给腾讯采集手机，不是腾讯地图 Key、手机注册凭据或监控台密码。不要写进仓库、前端、日志或群消息。未配置或不足 32 位时腾讯服务关闭，原端流程可继续工作。
5. 按现场域名配置 HTTPS 反代。手机服务根地址若为 `https://域名/collector`，将 `POST /collector/api/v1/tencent/{claim,renew,release,result}` 分别转发到 `/api/v1/tencent/...`，保留 `Authorization`，勿依赖重定向。监控台入口沿用 `/station-dashboard`，放行 `GET /api/v1/collector-monitor/tencent`，保留 `X-Collector-Monitor-Key` 及查询参数，禁止缓存鉴权响应。不要将内部服务端口或数据库直接开放到公网。
6. 示例命令（按现场调整路径；修改 systemd 单元时先 `systemctl daemon-reload`）：

```sh
cd /opt/amap-crawler
/root/miniconda3/bin/python3 -m py_compile api_server.py collector_monitor.py monitor_scheduler.py site_exploration_bridge.py tencent_recovery.py
systemctl restart amap-api
systemctl is-active amap-api
curl -fsS http://127.0.0.1:8800/health
journalctl -u amap-api -n 60 --no-pager
```

## 验收和手机操作

- 先检查服务健康、日志中无持续 `Tencent queue unavailable`，再用原监控凭据登录，查看“腾讯补采”的扫描时间、按状态筛选及分页。可只读核对 `SELECT status, COUNT(*) FROM station_monitor_tencent_task GROUP BY status;`。**不要向生产环境发试探性 claim 或全停**，前者会占单，后者影响全组手机。队列为空不代表扫描失败。
- 隔离环境验收双向跨端等待、跨端未命中、互补免派、仅缺一项、换轮、重复回传、全停与租约过期。生产试点只在操作人确认后手动启动，核对站点最新值、独立历史、腾讯异名及剩余缺项。
- 高德采集 `0.1.42.42`（84）基于 `0.1.42.41`（83）合并，保留双端心跳、休息后恢复前台及跨端交接逻辑。仅采到有效电桩状态（包括空闲数为 0）或仅采到有效分时电价时，先保存并上传已有结果，缺项由服务端在跨端流程结束后判定是否交给腾讯补采。安排空闲窗口同签名覆盖更新；百度沿用已有单项先上传逻辑，无需换包。维护前核对手机，不改变原采集启停状态。更新后需**实际拔掉 USB**，优先用已授权无线连接确认 USB 已断，检查 Shizuku 仍运行及高德、百度拔线后的新心跳均为 `READY`，如停止则恢复后再复查。不能只靠插线状态判定通过，也不要为验证擅自开采。
- 腾讯采集 `0.2.0` 的[构建与操作说明](../../../tencent-android/README.md)。先确认同机其他采集已停，腾讯不参加高德、百度的自动切换。打开“任务服务设置”，填 HTTPS 根地址（不含 `/api/v1`）和专用令牌，确认无障碍已连接，点“开始任务站点采集”。无任务不会打开地图、不会回退到本地全量名单。监控全停会撤销腾讯在途租约，客户端下次续租或提交时发现失效；如需立即停止本机操作，在手机上停止。

## 回退

停止腾讯手机的补采并确认在途任务已归还或过期。如只需关闭补采，移除专用令牌并重启各 API 实例。若需完整回退，恢复成组备份的服务文件、静态资源和代理配置，移走本次新增模块，重启并复查健康、监控及原调度。保留新增队列表、游标和已入库的有效数据，不回灌旧快照。回退后旧版不再派发腾讯任务。
