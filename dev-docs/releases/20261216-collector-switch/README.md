# 高德与百度同机切换部署说明 · 2026-12-16

适用于已部署 12 月 14 日设备健康与重启功能的采集服务。本次更新共用的 Python API、采集监控台和两款手机采集程序。服务端包只包含部署文件和本说明。手机端由设备操作人更新。

## 从仓库获取版本

- 采集服务、监控台和高德采集位于 `AXXXt/amap-charging-station-crawler` 的 `codex/collector-monitor-device-control-20261125` 分支。请按交接消息中的提交号检出到临时目录，核对 `git rev-parse HEAD`。本次增量以 `0ad020526c94` 为基线。
- 百度采集位于 `hjw-alt/collector-baidu` 的 `codex/baidu-unified-release-20261204` 分支，配套提交为 `2f849ab75bef491625d128a7815837a6e1aa08dc`。服务器只需部署高德仓库中的以下 7 个文件，保留相对路径。

```text
api_server.py
collector_health.py
collector_monitor.py
device_control.py
fleet_control.py
collector-monitor/monitor.js
collector-monitor/monitor.css
```

## 发布服务端和监控台

1. 对照现网版本检查差异。若生产另有修改，请先合并。备份以上 7 个文件，使用 SQLite 在线备份功能备份 `MOBILE_DB_PATH` 指向的库。保留现网 `.env`、其他配置、服务账号和目录权限。
2. 从检出的提交同步五个 Python 文件到现有采集服务目录，通常是 `/opt/amap-crawler`。同步 `collector-monitor/monitor.js` 和 `collector-monitor/monitor.css` 到现有监控台静态目录，保留原页面和字体。如使用独立静态站点或缓存，同步更新并刷新缓存。仅使用离线包部署时，先解压到临时目录，在该目录执行 `sha256sum -c SHA256SUMS`，校验通过后再同步这 7 个文件。
3. 检查手机使用的 HTTPS 代理能将 `POST /api/v1/devices/me/rate-limit-switch` 连同 Authorization 转发给 `amap-api`，外部地址保留现有 `/collector/` 前缀配置。管理端继续使用原 `/api/v1/collector-monitor/devices/{device_id}/command`，新增 `SWITCH` 操作。保持现有管理鉴权。
4. 在采集服务目录内使用运行服务的 Python 环境检查代码，再重启 `amap-api`。启动时会自动为 SQLite 命令表增加 `switch_peer`、`switch_until`。无需手工迁移 MySQL，无新增 Python 依赖。保留原 station-dashboard Go 服务、日报服务和 EVCS 的运行状态。

```sh
cd /opt/amap-crawler
/root/miniconda3/bin/python3 -m py_compile api_server.py collector_health.py collector_monitor.py device_control.py fleet_control.py
systemctl restart amap-api
systemctl is-active amap-api
curl -fsS http://127.0.0.1:8800/health
journalctl -u amap-api -n 60 --no-pager
```

## 单机验收

- 同机安装同签名的高德采集 `0.1.42.36` 和百度采集 `0.1.90`，两款地图均可打开。操作者自行处理地图首次使用提示，开启两端无障碍并分别授权 Shizuku。两端使用同一调度服务，独立注册，勿复制设备令牌。亮屏解锁，等待两端心跳更新。
- 在采集设备列表中，从运行的高德端点“切到百度”。核对高德归还任务、关闭高德地图、百度地图进入前台、百度采集确认启动并领取百度任务，检查实际入库。然后从百度端点“切到高德”验证反向操作。百度计划休息期间不切换。若切换按钮不可用，可悬停查看原因。
- 高德提示操作过于频繁时，采集端先归还当前任务，通过 Shizuku 关闭并重开高德。每次成功重开后等待两分钟复查，成功完成采集任务后重置重试计数。连续两次仍限频才申请自动切换到百度。百度不会自动切回高德。请通过隔离测试验证限频逻辑，避免人为触发线上限频。
- 源端停止和目标端启动各有 90 秒执行时限。关闭失败、目标掉线或全停均不应继续交接。若失败，请检查两端心跳、屏幕、授权、休息与设备指令记录，再从监控台重新操作。启动成功还需核对后续领任务和入库。

## 回退

暂停试点设备，等待在途指令结束。按备份成组恢复五个 Python 文件及两个静态文件，重启 `amap-api`，复查健康接口和调度。保留新增数据库字段与线上业务数据。旧版服务不支持切换，新高德端在两次重启仍然限频时会暂停并提示升级服务。
