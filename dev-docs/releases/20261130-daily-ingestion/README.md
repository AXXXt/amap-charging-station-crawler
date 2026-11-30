# 每日入库统计更新（2026-11-30）

> 历史增量说明。最新“采集总览 + 今日未入库名单”版本已包含本页功能，请使用 [新版五文件部署说明](../20261130-collection-overview/README.md)。

本次新增监控台“每日入库”：今日、昨日同时展示入库条数、去重入库站点数和未入库站点数，分别列出百度、高德任务归属的分项。直接从远程仓库取得本次提交部署，无需另行传递增量包。

## 源码与更新范围

- 仓库：https://github.com/AXXXt/amap-charging-station-crawler.git
- 分支：codex/collector-monitor-device-control-20261125
- 发布版本：以本次交接消息给出的完整 commit 为准，不使用以后可能变化的分支 HEAD。
- 本次在远程提交 61aaa5401a282a30bfde752568089242252c2318 上增加每日统计，保留其中已有的日电价缓存、设备控制重试和历史客户端显示修复。

适用于已上线新版采集监控台的环境。运行目录为 /opt/amap-crawler，只更新以下四个运行文件：

- collector_monitor.py
- collector-monitor/index.html
- collector-monitor/monitor.js
- collector-monitor/monitor.css

统计测试、预览和部署文档随源码提交，无需复制到生产。若仍使用旧监控网页，先按 [原监控台切换方案](../../collector-monitor-cutover.md) 部署配套版本。

## 统计口径

1. 以数据库 received_at 为准，按北京时间自然日统计；今日是零点至数据截止时刻，昨日是完整一天。
2. 同站多次入库累计条数，每日站点覆盖按 source_key 去重；补采与主任务均计入，开新轮不清零。
3. 百度/高德每日分项按当前任务名单归属，跨端补采计回所属站点；现有速度按实际执行 App 统计。
4. 两日均按当前正式名单核对，名单变化会重算昨日；这是采集监控统计，不是原日报服务的冻结历史报表。
5. 无法核实的数据显示“—”，真实零入库显示 0；沿用最多 25 秒的入库统计缓存。

## 从仓库部署

生产目录历史上通过 scp 发布，不能假设 /opt/amap-crawler 是 Git checkout。下面在服务器的临时源码目录拉取固定版本，再按清单更新运行文件；保留运行目录原有配置和任务进度。若服务器无仓库访问权限，可由有权限的开发机取得同一固定提交，将这四个文件同步到服务器。

将 RELEASE_COMMIT 替换为交接消息给出的完整 commit，再执行：

```bash
set -e
RELEASE_COMMIT='<本次交接的完整commit>'
source_dir=$(mktemp -d /tmp/collector-monitor-source.XXXXXX)
git clone --single-branch --branch codex/collector-monitor-device-control-20261125 \
  https://github.com/AXXXt/amap-charging-station-crawler.git "$source_dir"
git -C "$source_dir" checkout --detach "$RELEASE_COMMIT"
git -C "$source_dir" rev-parse HEAD
```

先只读对比这四个文件与生产现有版本，确认差异属于本次新增统计和已同步的兼容修复；如生产还有未提交的其他修复，先合并保留，再更新。然后备份和部署：

```bash
backup_dir="/opt/amap-crawler/backups/monitor-daily-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$backup_dir/collector-monitor"
cp -p /opt/amap-crawler/collector_monitor.py "$backup_dir/"
cp -p /opt/amap-crawler/collector-monitor/index.html \
  /opt/amap-crawler/collector-monitor/monitor.js \
  /opt/amap-crawler/collector-monitor/monitor.css "$backup_dir/collector-monitor/"

cp "$source_dir/collector_monitor.py" /opt/amap-crawler/collector_monitor.py
cp "$source_dir/collector-monitor/index.html" \
  "$source_dir/collector-monitor/monitor.js" \
  "$source_dir/collector-monitor/monitor.css" /opt/amap-crawler/collector-monitor/
systemctl restart amap-api
systemctl is-active amap-api
```

保留原有 collector-monitor/public-sans.woff2、.env、设备登记、任务名单和采集进度。本次无需安装 Python 依赖、变更数据库结构、重建任务批次、修改 Nginx 或更新手机 App，沿用原有密码配置和运行环境。

原 station-dashboard Go 服务（8088）、日报定时任务及 EVCS 接口继续按原配置运行，不停止或重启 station-dashboard，不覆盖 /opt/evcs-station-dashboard/backend 的文件、数据库或配置。只重启采集 API（amap-api，8800）。

## 验收与回退

- 打开线上监控台并刷新，确认出现“每日入库”的今日、昨日日期和数字。
- 百度/高德入库条数、去重站点数、未入库站点数的合计分别等于每日总计。
- 切换近 10/30/60 分钟，只影响速度统计，不应改变每日统计。两次刷新间如有真实新入库，今日数字可增加。
- 按 received_at 的北京时间范围抽查数据库；跨零点后今日重新累计，昨日显示完整上一天。
- 确认设备控制、原速度与趋势正常，并只读检查原日报接口继续可用。
- 如需回退，将备份的这四个文件恢复后重启 amap-api，不恢复或删除数据库，不改原日报服务。

## 验证记录

每日统计通过 14 项后端监控测试、8 项真实浏览器交互检查和 JavaScript 语法检查。浏览器核对 1440/768/390px 布局、平台分项合计、零入库与不可用状态、北京时间跨零点显示。界面检查 0 FAIL；演示截图中的数字为样例，不代表生产统计。

与远程兼容修复集成后，另在不含生产 .env 或数据库配置的隔离副本中通过 111 项后端回归；5 项离线网页交互测试验证设备启停、STOP 同编号重试、回执清理和历史客户端显示，JavaScript 语法检查通过。

本次提交不包含 .env、数据库、手机安装包或模型密钥。生产部署由运维同事执行。
