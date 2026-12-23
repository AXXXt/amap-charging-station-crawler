# 腾讯站点采集 0.2.5（内部测试）

搜索列表、联想、详情和从电桩或电价页返回时使用同一套站名复核规则。允许同一品牌省略、重复或使用括号和连字符；允许“快速充电站 / 快充站”互换，以及充电站名末尾的“有限公司 / 有限责任公司 / 股份有限公司”省略。保留地名中间的公司名称、方向、分期、功率和编号，不接受不同品牌、截断名称或同分候选。上述别名需完整匹配分站标识；双方有详细地址时要求街道地址重合，否则需匹配区县。

新增独立的“高频采集 · 5公里竞品（腾讯补缺）”按钮。仅接收百度首采后的缺项，仍未补齐的交给高德；无任务时等待，不切换到普通采集。请先更新服务端，见[高频采集部署、开采及验收](../dev-docs/releases/20261222-high-frequency/README.md)。

这是独立的 Android 客户端。任务模式从已配置的采集 API 领取高德、百度正式任务在本端重试及适用的双向跨端补采后仍缺少的数据。无需腾讯地图 Web Service Key 或 Shizuku。服务端见[部署与回退说明](../dev-docs/releases/20261221-tencent-recovery/README.md)。

## 使用

1. 在 Android 10 或以上的 arm64-v8a 手机安装同签名测试包。确认腾讯地图可正常使用并已完成首次设置，准备好首页或搜索页。核对目标手机，确保同机没有其他程序在操作屏幕。腾讯不参加高德、百度的自动切换。
2. 手动开启腾讯采集无障碍服务。该权限可读屏、截图和执行手势，只在授权设备上启用。安装或开启权限不会自动采集。
   - Android 10：每次手动开始时需确认系统屏幕共享；拒绝或取消不会领任务。授权期间会有前台通知，可从通知停止。只在腾讯地图位于前台且需要识别图表时临时取帧，等待任务时不取帧。采集结束、停止或系统撤销授权后释放共享；重新开始需重新确认。
   - Android 11 及以上：沿用无障碍按需截图，不启用 Android 10 的屏幕共享服务。
3. 打开“任务服务设置”，填入部署同事提供的 HTTPS 服务根地址（例如 `https://域名/collector`，不加 `/api/v1`）和腾讯补采专用令牌。令牌不是地图 Key 或监控台密码。手动点“开始任务站点采集”。没有任务时不会打开地图，也不会改跑本地名单。
4. 保持竖屏、亮屏、腾讯地图前台。先查全名列表，再尝试全名、核心名、城市加核心名联想；结合名称及地址复核，不盲选同分候选。同品牌且完整站点标识一致、县区或地址有依据时，允许“平价桩”与“充电站”等尾词互换。搜索技术异常有限重试。仅缺状态就读取逐枪状态，仅缺价格就点击“分时段价格趋势”的**柱子**进入参考价页；两项都缺才查两项。遇到验证或未知界面停止，不操作支付、拨号和导航。
5. 切回“腾讯站点采集”，点首页独立的“停止采集”，任务和本地两种模式均可停止。腾讯地图里没有悬浮按钮。切回后地图操作暂停，30 秒不操作自动结束；切到无关应用会中止。步骤只保存文字，只有电桩和价格图表等无可读标签的控件需要临时在内存中识别画面，不保存图片。最近批次仅导出结果及回执 JSON（包括升级前的批次）。任务模式只回传任务与租约标识、匹配站名、采集时间、结果状态及所需字段，不上传截图和页面节点。记录与令牌保存在应用私有目录，卸载可能丢失本地数据。
6. 任务一次领取一站，约每 45 秒检查续租。网络异常时暂存一条待确认结果，下次手动开始优先重传；请勿随意修改服务地址。租约过期或校验拒绝时不覆盖原数据，原始记录仍可在本机核查。结束后如需继续，重新手动开始。

## 构建

准备 JDK 17、Android SDK 35、Gradle 8.9、Python 3。配置 `JAVA_HOME`、`ANDROID_HOME` 和 `gradle` 的 PATH。在本文件所在目录运行 PowerShell：

```powershell
python -X utf8 prepare.py
.\build.ps1 :app:lintDebug
```

`prepare.py` 用 Python 标准库下载并校验固定版本的 ONNX Runtime Android 和中文识别模型，首次构建 Gradle 也需要下载依赖。有已授权的本地依赖副本时，可改用 `python -X utf8 prepare.py --from-local <已有项目根目录>`（其下有 `android/app/libs` 和 `android/app/src/main/assets`）和 `./build.ps1 --offline :app:lintDebug`。许可与摘要在 `android/app/src/main/assets/licenses/`。产物为 `TencentCollector-debug.apk`，仅供内部测试。

仓库不含站表、令牌、模型、AAR 或真实采集记录。默认构建为任务版；如需授权的本地测试，在本文件同级放置 `stations.json`，内容为对象数组，每项包含 `station_name`、`city`、`district`、`station_address`。本地模式不上传。移除站表后应先运行 `gradle -p android clean`，再重新构建并核对 APK 不含站表。不要提交站表、真实样本或打包后的私有配置。

## 真机合成检查（不启动采集）

仅在已授权的调试机上使用。先通过 `adb devices -l` 核对序列号。下列命令不安装 APK，不触摸地图，使用虚构站点和静态样例验证解析、匹配及回传字段；不能替代部署后的端到端验收。

```powershell
$serial = '<核对后的序列号>'
$remote = '/data/local/tmp/tc-check-' + [guid]::NewGuid().ToString('N') + '.apk'
adb -s $serial push .\TencentCollector-debug.apk $remote
if ($LASTEXITCODE -ne 0) { throw 'push failed' }
try {
    adb -s $serial shell "chmod 444 $remote && CLASSPATH=$remote app_process /system/bin com.tigercode.tencentcollector.Checks"
    if ($LASTEXITCODE -ne 0) { throw 'checks failed' }
} finally {
    adb -s $serial shell rm -f $remote
}
```
