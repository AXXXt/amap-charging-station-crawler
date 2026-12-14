# 采集监控台：设备健康、异常通知、地图截图与重启追踪（2026-12-14）

先更新服务端和监控台，再用一台手机验证两个客户端，验收后分批升级。**智能重启、采集异常自动留图默认关闭**，按客户端单独保存。远程截图还需要手机端明确授权。

| 交付内容 | 仓库与分支 | 版本 |
| --- | --- | --- |
| Python 服务、监控台、高德采集端 | `AXXXt/amap-charging-station-crawler` · `codex/collector-monitor-device-control-20261125` | 本文所在提交，包含 `6d280d5` 补采退回修复；高德 `0.1.42.34`（76） |
| 百度采集端 | `hjw-alt/collector-baidu` · `codex/baidu-unified-release-20261204` | `56984a3df16ab7a3cca799459db7b760bc931a65`；百度 `0.1.89`（90） |

## 1. 备份与同步

- 在现有 `/opt/amap-crawler` 备份待更新的程序及静态文件、`.env`、`collector-monitor-devices.json`。确认服务实际使用的 `MOBILE_CONTROL_DB`（默认 `data/mobile_control.db`），用 SQLite 在线备份功能生成一致性备份，限制备份访问权限。保留设备登记、名单、地图 Key、MySQL 和采集进度，不清库、不重置批次。
- 已部署[地图重新启动版本](../20261214-device-map-restart/README.md)的环境，同步同一提交的 `api_server.py`、**`collector_health.py`（新增）**、`collector_monitor.py`、`device_control.py`、`fleet_control.py`、`site_exploration_bridge.py`。不要遗漏 `fleet_control.py`，重启退还补采次数依赖它。更早版本先按上版说明补齐 `nonformal_collection.py` 等运行依赖。
- 同步 `collector-monitor/index.html`、`collector-monitor/monitor.js`、`collector-monitor/monitor.css`，保留字体等静态资源。如另有静态发布目录，同步更新并刷新缓存。不要把开发环境配置、测试库、截图或预览服务同步到线上。

## 2. 服务环境与启动

沿用生产的 `COLLECTOR_MONITOR_KEY` 强密钥。需要企业微信群通知时，在实际服务环境或受保护的 `.env` 设置 `COLLECTOR_WECHAT_WEBHOOK`，格式为 `https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=机器人密钥`。不配置则只在站内显示异常。请勿提交或转发真实密钥。企业微信只发送异常和解除的文字消息，不发送截图。

手机服务地址和管理台都使用 HTTPS。检查反向代理：管理端 `/api/v1/collector-monitor` 及子路径、手机端 `POST /api/v1/devices/me/map-capture` 在各自域名下都转给 `amap-api`，保留鉴权头，允许至少 1 MiB 请求体。截图响应必须保留 `private, no-store`，不要开放静态图片目录或公共缓存。

在 `amap-api` 实际使用的 Python 环境安装 Pillow。下列命令按现有目录和解释器编写，检查不通过先停止发布：

```sh
cd /opt/amap-crawler
/root/miniconda3/bin/python3 -m pip install Pillow
/root/miniconda3/bin/python3 -c 'from PIL import Image; print(Image.__version__)'
/root/miniconda3/bin/python3 -m py_compile api_server.py collector_health.py collector_monitor.py device_control.py fleet_control.py site_exploration_bridge.py
systemctl restart amap-api
systemctl is-active amap-api
curl -fsS http://127.0.0.1:8800/health
journalctl -u amap-api -n 80 --no-pager
```

启动时自动增量初始化 SQLite 表和字段，确保数据库目录可写、有可用空间。无需手工执行 MySQL 迁移，不用重启 station-dashboard Go 服务（8088）、日报任务或 EVCS。

## 3. 手机升级与单机验收

1. 分别在主仓库 `android/`、百度仓库根目录按原签名流程构建对应 APK，核对版本后覆盖安装。不要卸载、清数据或换签名。检查原设备身份、采集模式和 HTTPS 地址，确认无障碍服务已连接，Shizuku 已运行且已授权对应客户端。
2. 等待新心跳，打开监控台「采集设备 → 健康与截图」，核对电量、温度、存储、网络、屏幕、地图版本和 Shizuku 状态。分别验证高德与百度，不要同时让两个地图抢占前台。
3. 截图需 Android 14 及以上。手机上勾选「允许管理员查看地图窗口及异常留图」，确保手机亮屏、已解锁、对应地图在前台。点击「获取截图」，确认仅返回对应地图窗口。未授权时不可截图。请求 30 秒超时，每客户端最多保留 12 条，截图 24 小时后过期并定期清理。
4. 在试点客户端单独保存「采集异常自动留图」，以可控测试异常验证异常中心、符合条件时的地图留图、异常解除，以及已配置的企业微信群实收。离线、锁屏或地图不在前台时不要预期有图。
5. 选试点客户端执行一次「重新启动」，观察「重启追踪」中手机确认、重新领任务、首次有效动态快照入库三个阶段。手机确认执行不等于已恢复入库。手动和自动重启都通过 Shizuku 关闭并重开对应地图，释放所选客户端的任务，退还本次占用的补采次数，不重启手机。
6. 确认上述流程后，仅为试点客户端开启「智能重启」。在线、健康检查通过、地图在前台、持有有效 MySQL 任务且 5 分钟无进展才尝试自动重启。停采、休息、锁屏或无任务时不触发。自动重启间隔至少 10 分钟，半小时最多两次。观察实际入库与告警后再分批开启。

## 验证范围与回退

交接前：Python 回归 220 项通过、1 项跳过；网页 9 项通过；两端 Android 单元测试及 Debug 构建通过。Redmi K60（Android 15）在隔离服务验证了两端健康上报、未授权拒绝、授权后手动截图和模拟连续失败后的自动留图。自动重启的租约校验、补采退回及限频使用隔离测试，企业微信使用模拟发送。生产环境真实任务入库、自动恢复和群消息实收仍需验收。

回退时先关闭试点客户端两项自动策略，必要时在手机撤销截图授权。将备份的服务代码、网页和相关配置成组恢复，重启 `amap-api` 并复查健康及领任务流程。保留新增业务数据，不直接用旧数据库覆盖线上库。
