# 高频采集：最近 12 轮回看与电价、服务费报告｜2026-12-23

**给采集 API 和监控台部署同事。** 只更新服务端及监控台，不升级手机、不切数据库、不改表、不重置轮次、不改采集周期和启停状态。新增一个服务端密钥 `HF_REPORT_API_KEY`，请走私密渠道配置。无需另收压缩包或下载百度仓库。

## 1. 从 Git 获取本次发布

在独立工作目录执行（需仓库读取权限）。**不要在运行目录切分支、直接 pull 或整库覆盖**。核对输出的完整提交号与交接消息一致；不一致先停下确认。不要只拉 `master` 或旧高频分支。

```sh
git clone --single-branch --branch codex/high-frequency-report-20261223 https://github.com/AXXXt/amap-charging-station-crawler.git hf-report-20261223
cd hf-report-20261223
git rev-parse HEAD
```

前提：现网已经有 12 月 22 日的高频调度、监控页及站点名单。若还没有高频功能，或已应用过本次增量，停止并核对版本。用当前服务的**完整源码副本**准备独立候选目录，保留现有控制库实现、业务配置、名单及依赖。记录现网版本，备份现有代码、页面、配置和持久化状态，确认维护窗口、在途任务与采集启停状态。

- 本分支基于 `codex/high-frequency-20261222` 的 `bd6f10c`，完整树仍为 SQLite 控制库。该基线与 `a5e13fb` 的相关服务端和页面文件一致。
- 若现场已使用 MySQL 控制库（`collector_runtime.hf_state`），**不能把本分支的整份 `api_server.py` 或 `high_frequency.py` 盖上去**。下面的增量方式已在 SQLite 和 MySQL 两个高频基线上核验，保留现场的数据库访问逻辑。不含任何控制库迁移工具、生产配置或数据。

## 2. 两种控制库都用下面的增量方式

在上一步新克隆的仓库根目录，用 Bash 执行。先把 `CANDIDATE` 设为待发布的独立候选源码根目录（包含 `api_server.py`，**不是线上目录，也不是上面的新克隆**）。`git diff` 只取 7 个运行文件，不包含测试、密钥和示例配置。检查失败请核对现场差异，禁止强制应用或覆盖。

```bash
set -eu
: "${CANDIDATE:?请先将 CANDIDATE 设为独立候选源码根目录的绝对路径}"
BASE=bd6f10c66ce4e9bef4617b89e01a26b2841d21ec
test "$(git rev-parse HEAD^)" = "$BASE"
test -f "$CANDIDATE/api_server.py"
test -f "$CANDIDATE/config/high_frequency_stations.json"
test "$(cd "$CANDIDATE" && pwd -P)" != "$(pwd -P)"
PATCH=$(mktemp)
trap 'rm -f -- "$PATCH"' EXIT
git diff --no-ext-diff --unified=1 "$BASE" HEAD -- \
    api_server.py high_frequency.py high_frequency_history.py high_frequency_report.py \
    collector-monitor/index.html collector-monitor/monitor.js collector-monitor/monitor.css > "$PATCH"
test "$(grep -c '^diff --git ' "$PATCH")" -eq 7
git -C "$CANDIDATE" apply --stat "$PATCH"
git -C "$CANDIDATE" apply --check --whitespace=error-all "$PATCH"
git -C "$CANDIDATE" apply --whitespace=error-all "$PATCH"
```

审阅候选目录差异，确认只改上述文件。不要替换 `.env`、名单、数据库、日志和虚拟环境。若目标目录存在未合并的业务修改，逐项核对，先在预发布环境验证。旧增量包与 Git 版本二选一，不能重复应用。

## 3. 服务器配置与上线

1. 用服务自己的 Python 环境检查依赖与语法，`requests` 如缺少先按内部依赖管理流程安装。无需在候选目录启动第二套正式服务。

   ```sh
   cd "$CANDIDATE"
   python3 -c 'import requests, fastapi, pydantic, pymysql'
   python3 -m py_compile api_server.py high_frequency.py high_frequency_history.py high_frequency_report.py
   ```

2. 给所有 API Worker 私密注入 `HF_REPORT_API_KEY`，放在原受控凭据服务或仅运行账号可读、未纳入 Git 的 `.env` 中（进程环境变量优先）。沿用原 `COLLECTOR_MONITOR_KEY`。不要把密钥写进代码、前端、命令行、日志或群消息。服务器需能通过 HTTPS 访问 `vip.moma.cmecloud.cn`，接口 `/v1/chat/completions`，模型固定为 `deepseek-v4.1-flash-1017`。仅点击生成时请求模型；发送匿名汇总和差额判断，不发送站名、地址、设备、任务凭据及原始价表。
3. 确认反代放行 `POST /api/v1/collector-monitor/high-frequency/report`，透传 `X-Collector-Monitor-Key`、JSON 请求体和响应，禁用缓存，建议读取超时至少 45 秒。保留原有 GET 和名单管理路由。接口只接受所选轮次的 `number` 与 `startedAt`（秒）；过期轮次返回 409，刷新后重选。
4. 按现有发布流程在维护窗口同步切换全部 API Worker、使用该代码的调度进程和静态资源，避免混跑。独立托管静态资源时同步更新 HTML、JS、CSS 并清缓存。若现场为 `amap-api` 单元和本机 8800 端口，切换后按需执行：

   ```sh
   systemctl restart amap-api
   systemctl is-active amap-api
   curl -fsS http://127.0.0.1:8800/health
   ```

## 4. 验收与回退

- 健康检查应返回 `{"status":"ok"}`。使用原监控账号打开 `/station-dashboard#high-frequency`，核对已有轮次、历史参考标记与本轮统计；选历史轮次后刷新应保持只读。无可回看的数据时等待自然开轮，不为验收启动、停止、领取或删除任务。
- 选择有价表的轮次，点一次「生成总结报告」，核对电费、服务费、总价、同站上轮对比和复用标记；试复制和下载。看到模型名称与解读才代表 AI 接通。若只能看到本地统计，请核对进程密钥、服务端出网与反代超时，不要回传密钥。模型不可用不影响查看本地分析。相同汇总的成功解读进程内缓存 10 分钟，最多 48 项。
- 如出现服务异常、数据错位或调度异常，按原发布流程一起回退 API、调度和页面到备份版本，恢复必要配置并再做健康检查。不要回灌旧库、覆盖新入库记录或重置任务。请反馈部署提交号、健康状态、页面与报告验收结果。
- 开发验证可在本次新克隆的隔离环境执行 `python -m unittest test_high_frequency_report test_high_frequency` 和 `node --test test_collector_monitor_ui.mjs`。不要在生产上跑测试或使用生产数据库做回归。

## 使用

1. 登录监控台，打开「高频采集」。实时页枪数和分时总价独立回看最近一次有效值；带「第 N 轮」的只是历史参考，不增加本轮完成数。显示「复用」的是本轮采用的当日有效价表，并非新报价。悬停在价格上可看匹配到的费用明细。
2. 在轮次选择框中回看已有记录。历史页只读，刷新不跳回实时；通过「回到实时」恢复名单操作。当前轮之外最多保留最近 12 轮，切轮才归档。旧版高频记录只在快照未满时按近 24 小时和轮号有界回查，约两分钟刷新缓存。仅还原可追溯的高频入库字段，不以未入库推断失败。升级前当前轮只有状态、没有价格明细时，不补造数字。
3. 点击「生成总结报告」分析所选轮次的快照，可复制或下载 TXT，包括分站价格明细与模型解读。进度变化后可重新生成。浏览、轮询和选择轮次不会触发模型；只读预览模式不发报告请求。

## 分析口径

- 按**所选轮次开始的北京时间**匹配分时表，单位元/度，不代表实时实付价。快、慢、超充按来源实际提供的类型分开。分别展示电费、服务费、总价；无总价时可用两项相加，不倒推缺失分项。零服务费保留。分项不全或合计不符时只按有效总价统计，不归因；重叠且冲突的时段不参与时点统计。
- **站间价差**：同一周边组、同平台、同充电类型的时点总价比较，指出最大差额、涉及站点和分项差额。**日内价差**：只比较同站同类型完整价表中的高低时段。分时范围不能当作调价幅度。
- **上轮变化**：仅比较紧邻上轮、同站同平台同类型且时段一致的新报价。新报价可与上一轮明确标注的复用价表比较；本轮复用、跨时段、无新报价或无上轮的都不判断涨跌。总价不变但分项相抵也会注明。不同轮枪数仅比较同站同容量样本，不将零空闲判为故障。
