package com.tigercode.evcollector.engine

import com.tigercode.evcollector.core.engine.DailyTariffCache
import com.tigercode.evcollector.core.engine.DailyTariffPolicy

import android.content.Context
import android.os.SystemClock
import android.os.Build
import com.google.gson.Gson
import com.tigercode.evcollector.AppPreferences
import com.tigercode.evcollector.accessibility.ChargingAccessibilityService
import com.tigercode.evcollector.core.engine.AmapNavigationPolicy
import com.tigercode.evcollector.core.engine.CollectionPacingPolicy
import com.tigercode.evcollector.core.engine.StationCardCapturePolicy
import com.tigercode.evcollector.core.engine.AmapSliderRestartPolicy
import com.tigercode.evcollector.core.engine.HumanVerificationDetector
import com.tigercode.evcollector.core.engine.NetworkErrorDetector
import com.tigercode.evcollector.core.engine.SearchEntryPolicy
import com.tigercode.evcollector.core.engine.StationMatcher
import com.tigercode.evcollector.core.model.NodeSnapshot
import com.tigercode.evcollector.core.model.PageKind
import com.tigercode.evcollector.core.model.PricePeriod
import com.tigercode.evcollector.core.model.StationCandidate
import com.tigercode.evcollector.core.model.ChargingPileDetail
import com.tigercode.evcollector.core.model.StationDetail
import com.tigercode.evcollector.core.parser.DetailPageClassifier
import com.tigercode.evcollector.core.parser.DetailPageType
import com.tigercode.evcollector.core.parser.DetailParser
import com.tigercode.evcollector.core.parser.ChargingPileDialogParser
import com.tigercode.evcollector.core.parser.PageAssessor
import com.tigercode.evcollector.core.parser.PriceDetailParser
import com.tigercode.evcollector.core.parser.ResultMerger
import com.tigercode.evcollector.core.parser.SearchListSnapshotParser
import com.tigercode.evcollector.core.parser.ChargingStationAlias
import com.tigercode.evcollector.core.parser.StationDetailScope
import com.tigercode.evcollector.core.parser.StationNameNormalizer
import com.tigercode.evcollector.data.CollectorRepository
import com.tigercode.evcollector.data.ScanTaskEntity
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.math.max
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class StationNotFoundException(
    val stationName: String,
) : IllegalStateException("搜索结果中未找到目标站点: $stationName")

class IncompleteStationCardException(message: String) : IllegalStateException(message)

class HumanVerificationException(
    val phrase: String,
    val pageExcerpt: String = "",
) : IllegalStateException("检测到人机验证: $phrase")

class DetailPageRiskControlException(
    val stationName: String,
    val phrase: String,
    val pageExcerpt: String = "",
) : IllegalStateException("详情页触发风控($phrase): $stationName")

class SuggestionSearchNotStartedException(
    val stationName: String,
    val stage: String,
    val detail: String = "",
) : IllegalStateException("联想搜索未真正开始($stage): $stationName")

enum class CollectionState(val label: String) {
    IDLE("待机"),
    WAITING_SERVICE("等待无障碍服务"),
    PAUSED("限速暂停"),
    OPENING_AMAP("打开高德地图"),
    SCANNING_RESULTS("扫描搜索结果"),
    OPENING_DETAIL("进入站点详情"),
    READING_DETAIL("读取站点详情"),
    OPENING_PRICE("打开分时电价"),
    READING_PRICE("读取分时电价"),
    RETURNING("返回列表"),
    SAVING("保存站点"),
    DONE("完成"),
    STOPPED("已停止"),
    ERROR("异常"),
}

fun interface CollectionListener {
    fun onEvent(
        state: CollectionState,
        message: String,
        stationCount: Int,
        currentStation: String,
    )
}

private sealed interface PriceEntryResult {
    data class Opened(val snapshot: NodeSnapshot) : PriceEntryResult
    object UniformPrice : PriceEntryResult
    data class NotFound(val entryClicked: Boolean = false) : PriceEntryResult
}

private data class ChargingPileCollectionResult(
    val detail: StationDetail, val completed: Boolean, val dialogClosed: Boolean,
)

class CollectionEngine(
    private val context: Context,
    private val repository: CollectorRepository,
    private val uploadLocalResults: suspend () -> Int,
) {
    private val gson = Gson()
    private val listeners = CopyOnWriteArrayList<CollectionListener>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val runMutex = Mutex()
    private var activeJob: Job? = null
    private var verificationStation = ""
    @Volatile var monitorStep: String = ""
        private set

    @Volatile
    private var stopRequested = false

    @Volatile
    private var collectedCount = 0

    private val batchTargetMin = 25
    private val batchTargetMax = 30
    private val batchCooldownMinMs = 5 * 60 * 1000L
    private val batchCooldownMaxMs = 8 * 60 * 1000L
    private val detailEntryTimes = ArrayDeque<Long>().apply {
        addAll(AppPreferences.pacingDetailEntryTimes(context))
    }
    private var batchCompletedCount = AppPreferences.pacingBatchCompletedCount(context)
    private var batchTarget = AppPreferences.pacingBatchTarget(context)
        .takeIf { it in batchTargetMin..batchTargetMax }
        ?: Random.nextInt(batchTargetMin, batchTargetMax + 1)
    private var batchCooldownUntilMs = AppPreferences.pacingCooldownUntil(context)

    private val MAX_PRICE_CLICK_ATTEMPTS = 2
    private val MAX_TARGET_RESULT_SCROLLS = 1

    private val whitespaceRegex = Regex("\\s+")

    private val listLoadingKeywords = listOf("正在加载", "加载中", "加载更多")
    private val listEndKeywords = listOf("暂无更多内容", "没有更多了", "没有更多结果", "已经到底了")

    init {
        val nowMs = System.currentTimeMillis()
        if (batchCooldownUntilMs in 1..nowMs) {
            resetBatchCycle()
        } else {
            persistPacingState(nowMs)
        }
    }

    fun addListener(listener: CollectionListener) {
        listeners.addIfAbsent(listener)
    }

    fun removeListener(listener: CollectionListener) {
        listeners.remove(listener)
    }

    fun isRunning(): Boolean = activeJob?.isActive == true

    fun startLocal(
        city: String,
        district: String,
        keyword: String,
        listener: CollectionListener? = null,
    ) {
        listener?.let { listeners.addIfAbsent(it) }
        if (activeJob?.isActive == true) {
            emit(CollectionState.SCANNING_RESULTS, "采集任务已在运行", collectedCount, "")
            return
        }
        stopRequested = false
        collectedCount = 0
        activeJob = scope.launch {
            try {
                val details = runRegion(city, district, keyword)
                try {
                    val uploaded = uploadLocalResults()
                    emit(
                        CollectionState.DONE,
                        "采集完成，已同步 ${details.size} 条结果；本次上传 $uploaded 条待同步记录",
                        collectedCount,
                        "",
                    )
                } catch (error: Exception) {
                    emit(
                        CollectionState.DONE,
                        "采集完成，${details.size} 条结果已本地保存；数据库同步失败，稍后可在同步时重试",
                        collectedCount,
                        "",
                    )
                    AppPreferences.appendLog(
                        context,
                        "本地扫描结果同步失败: ${error.message ?: error.javaClass.simpleName}",
                    )
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                stopRequested = false
                emit(
                    CollectionState.ERROR,
                    error.message ?: error.javaClass.simpleName,
                    collectedCount,
                    "",
                )
                AppPreferences.appendLog(
                    context,
                    "采集异常: ${error.message ?: error.javaClass.simpleName}",
                )
            }
        }
    }

    suspend fun stopForRemote() {
        stop()
        activeJob?.cancelAndJoin()
        activeJob = null
    }

    fun stop() {
        stopRequested = true
        emit(CollectionState.STOPPED, "停止请求已发送", collectedCount, "")
    }

    suspend fun runRegion(city: String, district: String, keyword: String): List<StationDetail> =
        runMutex.withLock {
            withContext(Dispatchers.Main.immediate) {
                stopRequested = false
                collectedCount = 0
                val service = waitForService() ?: throw IllegalStateException(
                    "无障碍服务未连接，请先到系统设置开启采集助手"
                )
                emit(CollectionState.OPENING_AMAP, "打开高德地图", 0, "")
                ensureAmapAdClosed(service)

                val query = buildQuery(city, district, keyword)
                emit(CollectionState.SCANNING_RESULTS, "搜索 $query", 0, "")
                humanDelay(1500L, 3000L)
                if (!openSearchViaSearchBar(service, query)) {
                    service.openAmapSearch(query)
                }
                var snapshot = waitForSearchResults(service, query)
                if (snapshot == null) {
                    if (stopRequested) {
                        emit(CollectionState.STOPPED, "搜索未完成，停止本次采集", 0, "")
                        return@withContext emptyList()
                    }
                    throw IllegalStateException("高德地图搜索页打开失败: $query")
                }

                val collected = mutableListOf<StationDetail>()
                val seenCards = mutableSetOf<String>()
                var unchangedScrolls = 0
                var lastPageSignature: String? = null
                var loadingWaits = 0
                var consecutiveRecoveryFails = 0

                verificationStation = ""
                while (!stopRequested) {
                    awaitReadyForNextTask()
                    if (stopRequested) break
                    snapshot = waitForPage(6000, 550) { root ->
                        val kind = PageAssessor.assess(root).kind
                        kind == PageKind.SEARCH_RESULTS || kind == PageKind.POPUP
                    }
                    if (snapshot == null) {
                        consecutiveRecoveryFails += 1
                        emit(
                            CollectionState.RETURNING,
                            "搜索结果页不可用，尝试重新打开列表",
                            collected.size,
                            "",
                        )
                        var recovered = false
                        repeat(2) {
                            if (stopRequested) return@repeat
                            recoverSearchResults(service, query)
                            snapshot = waitForPage(7000, 600) { root ->
                                val kind = PageAssessor.assess(root).kind
                                kind == PageKind.SEARCH_RESULTS || kind == PageKind.POPUP
                            }
                            if (snapshot != null) {
                                recovered = true
                                return@repeat
                            }
                            if (consecutiveRecoveryFails >= 2) {
                                humanDelay(6000L, 10000L)
                            }
                        }
                        if (!recovered) {
                            val waitMs = max(8000L, 15_000L * consecutiveRecoveryFails)
                            emit(
                                CollectionState.RETURNING,
                                "列表恢复失败，等待 ${waitMs / 1000} 秒后继续",
                                collected.size,
                                "",
                            )
                            humanDelay(waitMs)
                        }
                        continue
                    }

                    if (!ensureAmapAdClosed(service)) {
                        humanDelay(500L, 900L)
                        continue
                    }
                    if (PageAssessor.assess(snapshot).kind == PageKind.POPUP) {
                        dismissPopup(service)
                        continue
                    }

                    checkPageRisk(snapshot)
                    if (stopRequested) break

                    val cards = StationMatcher.visibleStationCards(snapshot)
                    if (cards.isNotEmpty()) consecutiveRecoveryFails = 0
                    val nextCard = cards.firstOrNull { card ->
                        card.clickVisible &&
                        cardFingerprint(card) !in seenCards
                    }
                    if (nextCard == null) {
                        if (isListLoading(snapshot)) {
                            loadingWaits += 1
                            if (loadingWaits < 4) {
                                emit(
                                    CollectionState.SCANNING_RESULTS,
                                    "列表加载中，等待更多站点",
                                    collected.size,
                                    "",
                                )
                                humanDelay(1000L, 1600L)
                                continue
                            }
                            loadingWaits = 0
                        }
                        if (isListEnd(snapshot)) {
                            emit(
                                CollectionState.DONE,
                                "列表已加载到末尾，结束扫描",
                                collected.size,
                                "",
                            )
                            break
                        }
                        val currentSignature = cards.joinToString("|") { cardFingerprint(it) }
                        if (currentSignature != lastPageSignature) {
                            lastPageSignature = currentSignature
                            unchangedScrolls = 0
                            emit(
                                CollectionState.SCANNING_RESULTS,
                                "当前页均为已采集站点，继续向下滚动",
                                collected.size,
                                "",
                            )
                            if (!scrollResultsDown(service, snapshot, query)) {
                                recoverSearchResults(service, query)
                                snapshot = waitForSearchResults(service, query) ?: break
                            }
                            continue
                        }
                        unchangedScrolls += 1
                        if (unchangedScrolls >= 2) {
                            emit(
                                CollectionState.DONE,
                                "连续滚动页面无变化，结束扫描",
                                collected.size,
                                "",
                            )
                            break
                        }
                        emit(
                            CollectionState.SCANNING_RESULTS,
                            "向下滚动查找更多站点",
                            collected.size,
                            "",
                        )
                        if (!scrollResultsDown(service, snapshot, query)) {
                            recoverSearchResults(service, query)
                            snapshot = waitForSearchResults(service, query) ?: break
                        }
                        continue
                    }
                    unchangedScrolls = 0
                    loadingWaits = 0
                    lastPageSignature = null

                    if (!ensureAmapAdClosed(service)) {
                        humanDelay(500L, 900L)
                        continue
                    }
                    seenCards.add(cardFingerprint(nextCard))
                    humanDelay(800L, 1800L)
                    val detail = try {
                        collectStation(service, nextCard, city, district, query)
                    } catch (error: IncompleteStationCardException) {
                        service.globalBack()
                        humanDelay(650L, 1100L)
                        null
                    } finally {
                        verificationStation = ""
                    }
                    if (detail != null) {
                        collected.add(detail)
                        collectedCount = collected.size
                    }
                }

                emit(
                    if (stopRequested) CollectionState.STOPPED else CollectionState.DONE,
                    "采集结束，共 ${collected.size} 个站点",
                    collected.size,
                    "",
                )
                stopRequested = false
                collected
            }
        }

    suspend fun runStationTask(
        stationId: String,
        stationName: String,
        address: String,
        latitude: Double?,
        longitude: Double?,
        remoteTaskId: String = "",
        dailyTariff: DailyTariffCache? = null,
        requirePileDetails: Boolean = false,
        city: String = "",
        district: String = "",
    ): StationDetail? = runMutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            stopRequested = false
            collectedCount = 0
            val requestedName = stationName.trim()
            val matchAddress = ChargingStationAlias.matchAddress(address, city, district)
            beginVerificationStation(requestedName)
            require(requestedName.isNotBlank()) { "站点名称不能为空" }
            awaitReadyForNextTask()
            if (stopRequested) {
                emit(CollectionState.STOPPED, "限速等待期间收到停止请求", 0, requestedName)
                stopRequested = false
                return@withContext null
            }
            val service = waitForService() ?: throw IllegalStateException(
                "无障碍服务未连接，请先到系统设置开启采集助手"
            )

            emit(CollectionState.OPENING_AMAP, "打开高德地图", 0, requestedName)
            ensureAmapAdClosed(service)
            emit(CollectionState.SCANNING_RESULTS, "搜索 $requestedName", 0, requestedName)
            humanDelay(1500L, 3000L)
            if (!openSearchViaSearchBar(service, requestedName)) {
                service.openAmapSearch(requestedName)
            }
            val initialSnapshot = waitForSearchResults(service, requestedName, matchAddress)
            if (initialSnapshot == null) {
                if (stopRequested) {
                    emit(CollectionState.STOPPED, "搜索未完成，停止本次采集", 0, requestedName)
                    stopRequested = false
                    return@withContext null
                }
                throw IllegalStateException("高德地图搜索页打开失败: $requestedName")
            }
            var snapshot: NodeSnapshot = initialSnapshot

            var detail: StationDetail? = null
            var matchedTarget = false
            var scrollAttempts = 0
            var unchangedScrolls = 0
            var lastSignature = ""
            while (!stopRequested && scrollAttempts <= MAX_TARGET_RESULT_SCROLLS) {
                if (PageAssessor.assess(snapshot).kind == PageKind.POPUP) {
                    dismissPopup(service)
                    snapshot = waitForPage(8000, 650) { root ->
                        PageAssessor.assess(root).kind == PageKind.SEARCH_RESULTS
                    } ?: break
                    continue
                }
                checkPageRisk(snapshot)
                if (stopRequested) break

                val match = StationMatcher.bestMatch(snapshot, requestedName, matchAddress)
                if (match != null) {
                    if (match.isNameAlias) {
                        AppPreferences.appendLog(context, "站名兼容匹配（行政区与站点标识一致）: $requestedName → ${match.description}")
                    }
                    matchedTarget = true
                    val card = StationCandidate(
                        name = requestedName,
                        id = stationId,
                        address = address,
                        latitude = latitude,
                        longitude = longitude,
                        centerX = match.centerX,
                        centerY = match.centerY,
                        searchQuery = requestedName,
                        clickVisible = true,
                    )
                    detail = collectStation(
                        service = service,
                        card = card,
                        city = "",
                        district = "",
                        query = requestedName,
                        remoteTaskId = remoteTaskId,
                        dailyTariff = if (requirePileDetails) null else dailyTariff,
                        requirePileDetails = requirePileDetails,
                        detailStationName = match.detailStationName(requestedName),
                        matchAddress = matchAddress,
                    )
                    break
                }

                if (isListEnd(snapshot) || scrollAttempts >= MAX_TARGET_RESULT_SCROLLS) break
                val signature = StationMatcher.visibleStationCards(snapshot)
                    .joinToString("|") { cardFingerprint(it) }
                unchangedScrolls = if (signature.isNotBlank() && signature == lastSignature) {
                    unchangedScrolls + 1
                } else {
                    0
                }
                if (unchangedScrolls >= 2) break
                lastSignature = signature

                emit(
                    CollectionState.SCANNING_RESULTS,
                    "未匹配到目标站点，向下滚动查找 (${scrollAttempts + 1}/$MAX_TARGET_RESULT_SCROLLS)",
                    0,
                    requestedName,
                )
                // Remote station-detail tasks keep their existing target-search
                // behavior. The conservative overlap step is for batch/list
                // scanning only, where skipping an unseen card is costly.
                val scrolled = scrollResultsDown(
                    service,
                    snapshot,
                    requestedName,
                    conservative = false,
                )
                if (!scrolled) {
                    recoverSearchResults(service, requestedName)
                    snapshot = waitForSearchResults(service, requestedName, matchAddress) ?: break
                    continue
                }
                scrollAttempts += 1
                snapshot = waitForPage(7000, 600) { root ->
                    isConfirmedSearchResults(root, requestedName, matchAddress) ||
                        PageAssessor.assess(root).kind == PageKind.POPUP
                } ?: break
            }

            if (detail != null) {
                collectedCount = 1
                emit(CollectionState.DONE, "目标站点采集完成", 1, requestedName)
            } else if (stopRequested) {
                emit(CollectionState.STOPPED, "目标站点采集已停止", 0, requestedName)
            } else if (!matchedTarget) {
                // 搜索结果列表没有目标站点：尝试联想搜索兜底（点击搜索框保留
                // 原站名，不清空重输；联想列表命中后进入详情采集桩详情）。
                val fallbackDetail = runSuggestionFallback(
                    service = service,
                    matchAddress = matchAddress,
                    requestedName = requestedName,
                    stationId = stationId,
                    address = address,
                    latitude = latitude,
                    longitude = longitude,
                    remoteTaskId = remoteTaskId,
                    dailyTariff = if (requirePileDetails) null else dailyTariff,
                    requirePileDetails = requirePileDetails,
                )
                if (fallbackDetail != null) {
                    collectedCount = 1
                    stopRequested = false
                    emit(CollectionState.DONE, "联想详情采集完成", 1, requestedName)
                    detail = fallbackDetail
                } else {
                    emit(
                        CollectionState.DONE,
                        "联想搜索也没有对应站点，已跳过: $requestedName",
                        0,
                        requestedName,
                    )
                    stopRequested = false
                    throw StationNotFoundException(requestedName)
                }
            } else {
                emit(CollectionState.ERROR, "已找到目标站点，但详情采集失败: $requestedName", 0, requestedName)
            }
            stopRequested = false
            detail
        }
    }

    suspend fun runStationListSnapshotTask(
        stationId: String,
        stationName: String,
        address: String,
        latitude: Double?,
        longitude: Double?,
        remoteTaskId: String = "",
        city: String = "",
        district: String = "",
    ): StationDetail? = runMutex.withLock {
        withContext(Dispatchers.Main.immediate) {
            stopRequested = false
            collectedCount = 0
            val requestedName = stationName.trim()
            val matchAddress = ChargingStationAlias.matchAddress(address, city, district)
            beginVerificationStation(requestedName)
            require(requestedName.isNotBlank()) { "站点名称不能为空" }
            if (StationNameNormalizer.isGenericStationName(requestedName)) {
                AppPreferences.appendLog(context, "泛化名称，直接跳过: $requestedName")
                stopRequested = false
                throw StationNotFoundException(requestedName)
            }
            val service = waitForService() ?: throw IllegalStateException(
                "无障碍服务未连接，请先到系统设置开启采集助手"
            )

            emit(CollectionState.OPENING_AMAP, "列表快照：打开高德地图", 0, requestedName)
            ensureAmapAdClosed(service)
            emit(CollectionState.SCANNING_RESULTS, "列表快照：搜索 $requestedName", 0, requestedName)
            humanDelay(900L, 1800L)
            if (!openSearchViaSearchBar(service, requestedName)) {
                service.openAmapSearch(requestedName)
            }
            var snapshot = waitForSearchResults(service, requestedName, matchAddress) ?: throw IllegalStateException(
                "高德地图搜索页打开失败: $requestedName"
            )
            var matched = false
            var scrollAttempts = 0
            var lastSignature = ""
            var detail: StationDetail? = null
            while (!stopRequested && scrollAttempts <= MAX_TARGET_RESULT_SCROLLS) {
                val assessment = PageAssessor.assess(snapshot)
                if (assessment.kind == PageKind.POPUP) {
                    dismissPopup(service)
                    snapshot = waitForPage(8000, 650) { root ->
                        PageAssessor.assess(root).kind == PageKind.SEARCH_RESULTS
                    } ?: break
                    continue
                }
                checkPageRisk(snapshot)
                if (stopRequested) break

                val match = StationMatcher.bestMatch(snapshot, requestedName, matchAddress)
                if (match != null) {
                    matched = true
                    val card = StationCandidate(
                        name = requestedName,
                        id = stationId,
                        address = address,
                        latitude = latitude,
                        longitude = longitude,
                        centerX = match.centerX,
                        centerY = match.centerY,
                        searchQuery = requestedName,
                        clickVisible = false,
                    )
                    detail = SearchListSnapshotParser.parse(
                        requestedName = requestedName,
                        matchedName = StationNameNormalizer.preferredDisplayName(
                            match.description,
                            requestedName,
                        ),
                        values = match.values,
                        address = address,
                        stationId = stationId,
                    )
                    saveDetail(
                        card = card,
                        detail = detail,
                        city = "",
                        district = "",
                        query = requestedName,
                        remoteTaskId = remoteTaskId,
                    )
                    collectedCount = 1
                    emit(CollectionState.DONE, "列表快照采集完成", 1, requestedName)
                    break
                }

                val signature = StationMatcher.visibleStationCards(snapshot)
                    .joinToString("|") { cardFingerprint(it) }
                if (signature.isNotBlank() && signature == lastSignature) break
                lastSignature = signature
                emit(
                    CollectionState.SCANNING_RESULTS,
                    "未匹配到目标站点，向下滚动查找 (${scrollAttempts + 1}/$MAX_TARGET_RESULT_SCROLLS)",
                    0,
                    requestedName,
                )
                if (!scrollResultsDown(service, snapshot, requestedName, conservative = false)) break
                scrollAttempts += 1
                snapshot = waitForPage(7000, 600) { root ->
                    isConfirmedSearchResults(root, requestedName, matchAddress) ||
                        PageAssessor.assess(root).kind == PageKind.POPUP
                } ?: break
            }

            if (matched && detail != null) {
                stopRequested = false
                emit(CollectionState.DONE, "列表快照采集完成", 1, requestedName)
                detail
            } else {
                val fallbackDetail = runSuggestionFallback(
                    service = service,
                    matchAddress = matchAddress,
                    requestedName = requestedName,
                    stationId = stationId,
                    address = address,
                    latitude = latitude,
                    longitude = longitude,
                    remoteTaskId = remoteTaskId,
                )
                if (fallbackDetail != null) {
                    stopRequested = false
                    emit(CollectionState.DONE, "联想详情采集完成", 1, requestedName)
                    fallbackDetail
                } else {
                    stopRequested = false
                    throw StationNotFoundException(requestedName)
                }
            }
        }
    }

    private suspend fun runSuggestionFallback(
        service: ChargingAccessibilityService,
        matchAddress: String,
        requestedName: String,
        stationId: String,
        address: String,
        latitude: Double?,
        longitude: Double?,
        remoteTaskId: String,
        dailyTariff: DailyTariffCache? = null,
        requirePileDetails: Boolean = false,
    ): StationDetail? {
        if (stopRequested) return null
        emit(CollectionState.SCANNING_RESULTS, "NO_MATCH，尝试联想搜索: $requestedName", 0, requestedName)
        humanDelay(600L, 1100L)

        if (!reopenSearchSuggestions(service, requestedName)) {
            AppPreferences.appendLog(
                context,
                "联想搜索未真正开始（搜索框未打开），释放任务重试: $requestedName",
            )
            throw SuggestionSearchNotStartedException(requestedName, "INPUT_NOT_OPENED")
        }

        AppPreferences.appendLog(context, "等待联想列表(最多20秒): $requestedName")
        val suggestionSnapshot = waitForSuggestionList(service, requestedName, expectedAddress = matchAddress) ?: run {
            AppPreferences.appendLog(
                context,
                "联想搜索已输入但联想列表未出现，释放任务重试: $requestedName",
            )
            throw SuggestionSearchNotStartedException(requestedName, "SUGGESTION_LIST_MISSING")
        }
        val suggestionMatch = StationMatcher.bestSuggestionMatch(suggestionSnapshot, requestedName, matchAddress)
        if (suggestionMatch == null) {
            AppPreferences.appendLog(context, "联想列表已出现但没有匹配项，确认 NO_MATCH: $requestedName")
            return null
        }
        val detailName = suggestionMatch.detailStationName(requestedName)
        if (suggestionMatch.isNameAlias) {
            AppPreferences.appendLog(context, "联想站名兼容匹配（行政区与站点标识一致）: $requestedName → $detailName")
        }
        var detailSnapshot = try {
            openMatchedStationDetail(
                service, detailName, matchAddress, requestedName, allowSuggestions = true, entryName = requestedName,
            ) ?: run {
                AppPreferences.appendLog(context, "联想入口补点后仍未确认详情: $requestedName")
                return null
            }
        } catch (error: HumanVerificationException) {
            AppPreferences.appendLog(
                context,
                "联想详情页检测到人机验证，已暂停本机，等待人工完成: $requestedName",
            )
            throw error
        }

        val stationNameVisible = pageContainsStationName(detailSnapshot, detailName)
        if (!isConfirmedStationDetail(detailSnapshot, detailName)) {
            AppPreferences.appendLog(context, "未确认目标详情页，不读取列表卡片数据: $requestedName")
            return null
        }
        if (!stationNameVisible) {
            AppPreferences.appendLog(context, "联想详情页站点名不匹配，跳过: $requestedName")
            service.globalBack()
            humanDelay(600L, 1000L)
            return null
        }

        emit(CollectionState.READING_DETAIL, "等待详情首页电价和电桩状态", 0, requestedName)
        var detail = captureStationCard(
            service, detailName,
            parseVisibleDetail(detailSnapshot, detailName, address),
            timeoutMs = 8000L, maxScrolls = 1,
        )
        if (stopRequested) return null
        logMissingStationCardBeforeTariff(detail, requestedName)

        if (requirePileDetails) detail = collectNonformalPileDetails(service, detail, detailName)

        // The normal mode keeps reading station-page status.
        emit(CollectionState.READING_DETAIL, "联想详情：读取页面电桩状态", 0, requestedName)

        val reused = DailyTariffPolicy.reuse(detail, if (requirePileDetails) null else dailyTariff, "AMAP")
        if (reused != null) {
            detail = reused
            emit(CollectionState.READING_PRICE, "当前价核对一致，沿用今日分时方案，仅更新桩状态", 0, requestedName)
        } else {
        emit(CollectionState.OPENING_PRICE, "联想详情：采集分时电价", 0, requestedName)
        var suggestionPriceEntry: PriceEntryResult = openPriceDetail(service, detailName, 0)
        if (suggestionPriceEntry !is PriceEntryResult.Opened) {
            for (scrollIndex in 1..3) {
                if (stopRequested) break
                service.scrollDetailFromStation(detailName)
                humanDelay(900L, 1400L)
                val scrolled = service.freshSnapshot()
                if (scrolled != null) {
                    val parsed = StationCardCapturePolicy.read(scrolled, detailName)
                    if (parsed != null) {
                        detail = StationCardCapturePolicy.merge(detail, parsed)
                    }
                }
                suggestionPriceEntry = openPriceDetail(service, detailName, 0)
                if (suggestionPriceEntry is PriceEntryResult.Opened) break
            }
        }
        if (suggestionPriceEntry is PriceEntryResult.Opened) {
            val periods = PriceDetailParser.parse(suggestionPriceEntry.snapshot)
            detail = detail.copy(fastPrices = mergePricePeriods(detail.fastPrices, periods), priceScheduleCapturedAt = System.currentTimeMillis(), priceScheduleReused = false)
            backOneLevel(service)
            waitForPage(7000, 650) { root ->
                val assessment = PageAssessor.assess(root, detailName)
                assessment.kind == PageKind.DETAIL || assessment.expectedStationVisible
            }
            humanDelay(1200L, 2000L)
        }

        }

        val card = StationCandidate(
            name = requestedName,
            id = stationId,
            address = address,
            latitude = latitude,
            longitude = longitude,
            searchQuery = requestedName,
            clickVisible = false,
        )
        detail = captureStationCard(service, detailName, detail, timeoutMs = 5000L, maxScrolls = 2)
        if (stopRequested) return null
        saveDetail(
            card = card,
            detail = detail,
            city = "",
            district = "",
            query = requestedName,
            remoteTaskId = remoteTaskId,
        )
        collectedCount = 1
        service.globalBack()
        humanDelay(650L, 1100L)
        return detail
    }

    private suspend fun reopenSearchSuggestions(
        service: ChargingAccessibilityService,
        query: String,
    ): Boolean {
        if (!ensureAmapAdClosed(service)) return false

        // Preserve the 18-series flow: non-K60 devices keep their existing query.
        // K60 must clear and retype the task station name to refresh suggestions.
        // Slow devices can still be loading the result page, so retry opening.
        repeat(2) { attempt ->
            val opened = service.clickNodeByRegex("搜索框") ||
                service.clickTopSearchBar() ||
                service.focusSearchInput()
            if (opened) {
                if (isK60Device()) {
                    humanDelay(400L, 800L)
                    val retyped = service.setFocusedText(query)
                    AppPreferences.appendLog(
                        context,
                        if (retyped) "K60：已清空并重新输入站名，等待联想列表: $query"
                        else "K60：清空重输失败，重试打开搜索框: $query",
                    )
                    if (!retyped) {
                        humanDelay(500L, 800L)
                        return@repeat
                    }
                    humanDelay(2000L, 2300L)
                } else {
                    AppPreferences.appendLog(context, "已点击搜索框，保留原站名，等待联想列表加载(约2秒): $query")
                    humanDelay(2000L, 2300L)
                }
                return true
            }
            AppPreferences.appendLog(context, "联想搜索框打开失败(${attempt + 1}/2): $query")
            humanDelay(1500L, 2500L)
        }

        // Recover a stale result page; K60 still needs a successful input refresh.
        AppPreferences.appendLog(context, "联想搜索兜底重开高德搜索页: $query")
        service.openAmapSearch(query)
        humanDelay(2500L, 3500L)
        if (service.focusSearchInput()) {
            if (isK60Device()) {
                humanDelay(400L, 800L)
                if (!service.setFocusedText(query)) {
                    AppPreferences.appendLog(context, "K60：重开搜索页后清空重输失败，释放任务重试: $query")
                    return false
                }
                AppPreferences.appendLog(context, "K60：重开搜索页后已清空重输站名: $query")
            } else {
                AppPreferences.appendLog(context, "重开搜索页后已点击搜索框，等待联想列表加载(约2秒): $query")
            }
            humanDelay(2000L, 2300L)
            return true
        }
        return false
    }

    private fun isK60Device(): Boolean =
        Build.MODEL.contains("23013RK75C", ignoreCase = true)

    /** 当前页面是否仍停留在联想建议列表（用于判断点击是否生效）。 */
    private fun isSuggestionListPage(
        root: NodeSnapshot,
        query: String,
        expectedAddress: String = "",
    ): Boolean {
        val pageText = collectPageText(root)
        val match = StationMatcher.bestSuggestionMatch(root, query, expectedAddress)
        val belowSearch = match != null && match.centerY > 250
        val looksLikeResultList = "暂无更多内容" in pageText ||
            "展开列表" in pageText ||
            "查看地图" in pageText
        return match != null && belowSearch && !looksLikeResultList
    }

    private suspend fun waitForSuggestionList(
        service: ChargingAccessibilityService,
        query: String,
        timeoutMs: Long = 20_000L,
        expectedAddress: String = "",
    ): NodeSnapshot? {
        return waitForPage(timeoutMs, 500) { root -> isSuggestionListPage(root, query, expectedAddress) }
    }

    private fun parseVisibleDetail(
        snapshot: NodeSnapshot,
        requestedName: String,
        fallbackAddress: String,
    ): StationDetail {
        val parsed = StationCardCapturePolicy.read(snapshot, requestedName) ?: StationDetail()
        val total = listOf(parsed.fastTotal, parsed.superTotal, parsed.slowTotal)
            .mapNotNull { it.toIntOrNull() }
            .sum()
        return parsed.copy(
            stationName = requestedName,
            address = parsed.address.ifBlank { fallbackAddress },
            chargingPileTotal = if (total > 0) total else parsed.chargingPileTotal,
            sourcePage = "SUGGESTION_DETAIL",
            collectionMode = "VISIBLE_DETAIL",
        )
    }

    private fun pageContainsStationName(root: NodeSnapshot, requestedName: String): Boolean {
        val target = StationNameNormalizer.normalize(requestedName)
        if (target.isEmpty()) return false
        val page = StationNameNormalizer.normalize(collectPageText(root))
        if (target in page || StationDetailScope.hasSiteTitle(root, requestedName)) return true
        val prefix = target.take(minOf(12, target.length))
        return prefix.length >= 6 && prefix in page
    }

    private fun hasVisiblePriceOrPiles(detail: StationDetail): Boolean =
        detail.currentPrice.isNotBlank() ||
            detail.fastTotal.isNotBlank() ||
            detail.superTotal.isNotBlank() ||
            detail.slowTotal.isNotBlank() ||
            detail.chargingPileTotal > 0

    private data class StationDetailEntryTarget(
        val match: com.tigercode.evcollector.core.engine.StationMatch,
        val isSuggestion: Boolean,
    )

    private fun matchStationDetailEntry(
        root: NodeSnapshot,
        stationName: String,
        address: String,
        listQuery: String,
        allowSuggestions: Boolean,
    ): StationDetailEntryTarget? {
        if (isConfirmedSearchResults(root, listQuery, address)) {
            return StationMatcher.bestMatch(root, stationName, address)?.let {
                StationDetailEntryTarget(it, isSuggestion = false)
            }
        }
        // Back can hide the IME and clear focus without leaving suggestions.
        // Keep requiring the search editor/query to avoid matching detail titles.
        if (allowSuggestions &&
            (hasFocusedSearchInput(root) || SearchEntryPolicy.hasQueryEditor(root, listQuery)) &&
            isSuggestionListPage(root, stationName, address)
        ) {
            return StationMatcher.bestSuggestionMatch(root, stationName, address)?.let {
                StationDetailEntryTarget(it, isSuggestion = true)
            }
        }
        return null
    }

    private suspend fun waitForStableStationList(
        service: ChargingAccessibilityService,
        stationName: String,
        address: String,
        listQuery: String,
        allowSuggestions: Boolean,
        timeoutMs: Long,
    ): StationDetailEntryTarget? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        var previous: StationDetailEntryTarget? = null
        var keyboardDismissRequested = false
        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            // Cached roots may describe the previous search or a moved card.
            val root = service.freshSnapshot()
            if (root != null) {
                checkPageRisk(root)
                if (stopRequested) return null
                val current = matchStationDetailEntry(root, stationName, address, listQuery, allowSuggestions)
                val keyboardStillClosing = keyboardDismissRequested && service.inputMethodBounds().isNotEmpty()
                val targetObscured = current != null &&
                    service.isTapObscuredByKeyboard(current.match.centerX, current.match.centerY)
                if (keyboardStillClosing || targetObscured) {
                    if (!keyboardDismissRequested) {
                        keyboardDismissRequested = true
                        if (!service.hideKeyboardIfShown()) return null
                        AppPreferences.appendLog(context, "目标站点被键盘遮挡，收起键盘后重新读取列表: $stationName")
                    }
                    // The IME may animate out. Send Back only once in this wait,
                    // discard the old target, then require two stable snapshots.
                    previous = null
                    delay(250L)
                    continue
                }
                if (current != null && previous != null &&
                    current.isSuggestion == previous.isSuggestion &&
                    current.match.description == previous.match.description &&
                    kotlin.math.abs(current.match.centerX - previous.match.centerX) <= 12 &&
                    kotlin.math.abs(current.match.centerY - previous.match.centerY) <= 12
                ) return current
                previous = current
            } else {
                previous = null
            }
            delay(500L)
        }
        return null
    }

    private fun isConfirmedStationDetail(root: NodeSnapshot, stationName: String): Boolean {
        if (hasFocusedSearchInput(root) || isNetworkErrorPage(root)) return false
        // Reject the list before considering station names or price/pile text:
        // all of those can also appear on a search-result card.
        if (PageAssessor.assess(root).kind == PageKind.SEARCH_RESULTS) return false
        val assessment = PageAssessor.assess(root, stationName)
        if (!assessment.expectedStationVisible || assessment.kind == PageKind.POPUP) return false
        if (assessment.kind == PageKind.DETAIL || assessment.kind == PageKind.PRICE_DETAIL) return true
        val text = collectPageText(root)
        return assessment.kind == PageKind.UNKNOWN &&
            ("电站信息" in text || "营业时间" in text || "24小时价格趋势图" in text)
    }

    private suspend fun waitForFreshStationDetail(
        service: ChargingAccessibilityService,
        stationName: String,
        timeoutMs: Long,
        requireContent: Boolean = false,
    ): NodeSnapshot? {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (!stopRequested && SystemClock.elapsedRealtime() < deadline) {
            val root = service.freshSnapshot()
            if (root != null) {
                checkPageRisk(root)
                if (stopRequested) return null
                if (isNetworkErrorPage(root)) return root
                if (isConfirmedStationDetail(root, stationName) &&
                    (!requireContent || isLoadedStationDetail(root, stationName))
                ) return root
            }
            delay(350L)
        }
        return null
    }

    private suspend fun captureStationCard(
        service: ChargingAccessibilityService,
        stationName: String,
        initial: StationDetail,
        timeoutMs: Long,
        maxScrolls: Int,
    ): StationDetail {
        var detail = initial
        var stationPageVisible = false
        val missingBefore = StationCardCapturePolicy.missingFields(detail)
        if (missingBefore.isNotEmpty()) {
            AppPreferences.appendLog(context, "详情首页等待补读${missingBefore.joinToString("、")}: $stationName")
        }
        suspend fun readUntilReady(waitMs: Long) {
            val deadline = SystemClock.elapsedRealtime() + waitMs
            do {
                if (stopRequested) return
                stationPageVisible = false
                val root = service.freshSnapshot()
                if (root != null) {
                    checkPageRisk(root)
                    if (stopRequested || isNetworkErrorPage(root)) return
                    val observed = StationCardCapturePolicy.read(root, stationName)
                    if (observed != null) {
                        stationPageVisible = true
                        detail = StationCardCapturePolicy.merge(detail, observed)
                        if (StationCardCapturePolicy.isComplete(detail)) return
                    }
                }
                delay(350L)
            } while (!stopRequested && SystemClock.elapsedRealtime() < deadline)
        }
        readUntilReady(timeoutMs)
        for (attempt in 1..maxScrolls) {
            if (stopRequested || StationCardCapturePolicy.isComplete(detail) || !stationPageVisible) break
            emit(CollectionState.READING_DETAIL,
                "详情首页补读${StationCardCapturePolicy.missingFields(detail).joinToString("、")} ($attempt/$maxScrolls)",
                collectedCount, stationName)
            if (service.findPriceEntryBounds() != null) break
            if (!service.scrollDetailFromStation(stationName)) break
            humanDelay(900L, 1400L)
            readUntilReady(3500L)
        }
        if (missingBefore.isNotEmpty() && StationCardCapturePolicy.isComplete(detail)) {
            AppPreferences.appendLog(context,
                "详情首页补读成功，当前价=${detail.currentPrice}，超充=${detail.superAvailable}/${detail.superTotal}，" +
                    "快充=${detail.fastAvailable}/${detail.fastTotal}，慢充=${detail.slowAvailable}/${detail.slowTotal}: $stationName")
        }
        return detail
    }

    private suspend fun openMatchedStationDetail(
        service: ChargingAccessibilityService,
        stationName: String,
        address: String,
        listQuery: String,
        allowSuggestions: Boolean = false,
        entryName: String = stationName,
    ): NodeSnapshot? {
        val verifiedAddress = address.takeIf { entryName != stationName && ChargingStationAlias.sameSite(entryName, stationName) }
        emit(CollectionState.SCANNING_RESULTS, "等待搜索列表及目标站点加载: $stationName", collectedCount, stationName)
        if (waitForStableStationList(service, entryName, address, listQuery, allowSuggestions, 15000L) == null) {
            if (!stopRequested) {
                AppPreferences.appendLog(context, "未确认列表中的匹配站点，取消详情点击: $stationName")
            }
            return null
        }
        // At most one initial click and two supplemental clicks. Every click
        // consumes the existing entry permit and uses newly read coordinates.
        for (attempt in 0..2) {
            if (stopRequested || !awaitDetailEntryPermit(stationName)) return null
            val target = waitForStableStationList(
                service, entryName, address, listQuery, allowSuggestions, 4000L,
            )
            if (target == null) {
                // The page may have changed during the pacing wait. Do not
                // dispatch a list click onto a loading detail page.
                val changed = waitForFreshStationDetail(service, stationName, 10000L)
                return finishStationDetailEntry(service, stationName, changed, verifiedAddress)
            }
            if (stopRequested) return null
            // Recheck the task identity and location, not just the previous row's now-exact label.
            if (target.match.detailStationName(entryName) != stationName) return null
            val action = if (attempt == 0) "列表已确认，点击进入详情" else "仍在列表，重新匹配后补点第${attempt}次"
            emit(CollectionState.OPENING_DETAIL, "$action: $stationName", collectedCount, stationName)
            val clicked = service.clickAt(target.match.centerX, target.match.centerY)
            AppPreferences.appendLog(
                context,
                "$action，派发=$clicked，联想=${target.isSuggestion}，坐标=${target.match.centerX},${target.match.centerY}: $stationName",
            )
            var opened = waitForFreshStationDetail(service, stationName, if (attempt == 2) 14000L else 6000L)
            if (opened != null) return finishStationDetailEntry(service, stationName, opened, verifiedAddress)
            if (stopRequested) return null

            val latest = service.freshSnapshot()
            if (latest != null) checkPageRisk(latest)
            if (stopRequested) return null
            val stillOnList = latest != null &&
                matchStationDetailEntry(latest, entryName, address, listQuery, allowSuggestions) != null
            if (!stillOnList) {
                // No list is visible: give the detail time to render, with no
                // extra click that could hit an unrelated control.
                opened = waitForFreshStationDetail(service, stationName, 8000L)
                return finishStationDetailEntry(service, stationName, opened, verifiedAddress)
            }
            if (attempt < 2) {
                AppPreferences.appendLog(context, "点击后确认仍在列表，准备重新定位补点: $stationName")
            }
        }
        AppPreferences.appendLog(context, "补点两次后仍未确认目标详情，结束本次打开: $stationName")
        return null
    }

    private suspend fun finishStationDetailEntry(
        service: ChargingAccessibilityService,
        stationName: String,
        snapshot: NodeSnapshot?,
        verifiedAddress: String?,
    ): NodeSnapshot? {
        if (snapshot == null || stopRequested) return null
        val detail = if (isNetworkErrorPage(snapshot)) {
            recoverDetailNetworkError(service, stationName)
        } else {
            snapshot
        }
        if (detail == null || stopRequested || !isConfirmedStationDetail(detail, stationName)) return null
        if (verifiedAddress != null && !StationDetailScope.hasSiteTitle(detail, stationName, verifiedAddress)) return null
        AppPreferences.appendLog(context, "已确认进入目标详情页: $stationName")
        return detail
    }

    private suspend fun collectStation(
        service: ChargingAccessibilityService,
        card: StationCandidate,
        city: String,
        district: String,
        query: String,
        remoteTaskId: String = "",
        dailyTariff: DailyTariffCache? = null,
        detailStationName: String = card.name,
        matchAddress: String = card.address,
        requirePileDetails: Boolean = false,
    ): StationDetail? {
        if (verificationStation != card.name) beginVerificationStation(card.name)
        var detailSnapshot = openMatchedStationDetail(service, detailStationName, matchAddress, query, entryName = card.name) ?: run {
            if (!stopRequested) {
                emit(CollectionState.ERROR, "未能确认目标站点详情: ${card.name}", collectedCount, card.name)
            }
            return null
        }
        val rendered = waitForFreshStationDetail(service, detailStationName, 2500L, requireContent = true)
        if (rendered != null && !isNetworkErrorPage(rendered)) detailSnapshot = rendered

        var merged = StationCardCapturePolicy.read(detailSnapshot, detailStationName) ?: StationDetail()
        if (merged.stationName.isBlank()) {
            merged = merged.copy(stationName = card.name)
        }
        merged = captureStationCard(service, detailStationName, merged, timeoutMs = 8000L, maxScrolls = 1)
        if (stopRequested) return null
        detailSnapshot = service.freshSnapshot() ?: detailSnapshot
        // Read idle/total counts from the station page, then continue to tariff and service fees.
        emit(CollectionState.READING_DETAIL, "读取页面电桩状态，继续采集分时电价", collectedCount, card.name)
        if (detailSnapshot != null && isNetworkErrorPage(detailSnapshot)) {
            detailSnapshot = recoverDetailNetworkError(service, detailStationName) ?: run {
                emit(
                    CollectionState.ERROR,
                    "分时电价前网络异常且刷新失败: ${card.name}",
                    collectedCount,
                    card.name,
                )
                service.globalBack()
                humanDelay(1400L, 2200L)
                return null
            }
        }
        // Allow the existing network-page recovery before declaring the live fields missing.
        if (!StationCardCapturePolicy.isComplete(merged) && detailSnapshot != null) {
            val observed = StationCardCapturePolicy.read(detailSnapshot, detailStationName)
            if (observed != null) merged = StationCardCapturePolicy.merge(merged, observed)
        }
        logMissingStationCardBeforeTariff(merged, card.name)
        if (requirePileDetails) merged = collectNonformalPileDetails(service, merged, detailStationName)
        val reused = DailyTariffPolicy.reuse(merged, if (requirePileDetails) null else dailyTariff, "AMAP")
        if (reused != null) {
            merged = reused
            emit(CollectionState.READING_DETAIL, "当前价核对一致，沿用今日分时方案，仅更新桩状态", collectedCount, card.name)
            AppPreferences.appendLog(context, "分时价格沿用今日方案，原采集时间=${reused.priceScheduleCapturedAt}: ${card.name}")
        } else {
        val pageInfo = DetailPageClassifier.classify(detailSnapshot)
        val scrolls = maxOf(
            when (pageInfo.type) {
                DetailPageType.BASIC -> 3
                DetailPageType.FULL_TREND -> 5
                else -> minOf(maxOf(pageInfo.scrollsNeeded, 1), 3)
            },
            3,
        )

        // Never start the price flow while a pile dialog or an AMap ad is
        // still present. Use fresh accessibility snapshots because cached
        // state can lag behind a visual close animation.
        val adClosedBeforePrice = ensureAmapAdClosed(service)
        val dialogClosedBeforePrice = adClosedBeforePrice &&
            closeChargingPileDialogAndReturn(service, card.name)
        if (!dialogClosedBeforePrice) {
            AppPreferences.appendLog(
                context,
                "分时电价前无法确认电桩弹窗已关闭，跳过价格入口: ${card.name}",
            )
        }

        var priceClickAttempts = 0
        var priceEntry: PriceEntryResult = PriceEntryResult.NotFound()
        if (dialogClosedBeforePrice) {
        priceEntry = openPriceDetail(service, detailStationName, priceClickAttempts)
        if (priceEntry is PriceEntryResult.NotFound && priceEntry.entryClicked) {
            priceClickAttempts += 1
        }
        if (priceEntry !is PriceEntryResult.Opened) {
            for (scrollIndex in 1..scrolls) {
                if (stopRequested) break
                emit(
                    CollectionState.READING_DETAIL,
                    "详情滚动 $scrollIndex/$scrolls",
                    collectedCount,
                    card.name,
                )
                if (!service.scrollDetailFromStation(detailStationName)) {
                    humanDelay(300L, 700L)
                    service.scrollDetailFromStation(detailStationName)
                }
                humanDelay(1800L, 2600L)
                val scrolledSnapshot = service.snapshot() ?: continue
                if (isNetworkErrorPage(scrolledSnapshot)) {
                    val recovered = recoverDetailNetworkError(service, detailStationName)
                    if (recovered == null) {
                        emit(
                            CollectionState.ERROR,
                            "详情页网络异常且刷新失败: ${card.name}",
                            collectedCount,
                            card.name,
                        )
                        stopRequested = true
                        return null
                    }
                    detailSnapshot = recovered
                    val recoveredParsed = StationCardCapturePolicy.read(recovered, detailStationName)
                    if (recoveredParsed != null) {
                        merged = StationCardCapturePolicy.merge(merged, recoveredParsed)
                    }
                    continue
                }
                val parsed = StationCardCapturePolicy.read(scrolledSnapshot, detailStationName)
                if (parsed != null) {
                    merged = StationCardCapturePolicy.merge(merged, parsed)
                }
                val assessment = PageAssessor.assess(scrolledSnapshot, detailStationName)
                if (assessment.kind == PageKind.PRICE_DETAIL) {
                    service.globalBack()
                    humanDelay(1000L, 1800L)
                    continue
                } else if (assessment.kind == PageKind.SEARCH_RESULTS) {
                    break
                }
                if (priceEntry is PriceEntryResult.NotFound) {
                    priceEntry = openPriceDetail(service, detailStationName, priceClickAttempts)
                    if (priceEntry is PriceEntryResult.NotFound && priceEntry.entryClicked) {
                        priceClickAttempts += 1
                    }
                    if (priceEntry is PriceEntryResult.Opened) break
                }
            }
        }

        }

        when (priceEntry) {
            is PriceEntryResult.Opened -> {
                emit(
                    CollectionState.READING_PRICE,
                    "读取分时电价",
                    collectedCount,
                    card.name,
                )
                val periods = PriceDetailParser.parse(priceEntry.snapshot)
                merged = merged.copy(
                    fastPrices = mergePricePeriods(merged.fastPrices, periods),
                    priceScheduleCapturedAt = System.currentTimeMillis(),
                    priceScheduleReused = false,
                )
                backOneLevel(service)
                waitForPage(7000, 650) { root ->
                    val assessment = PageAssessor.assess(root, detailStationName)
                    assessment.kind == PageKind.DETAIL ||
                        (assessment.expectedStationVisible &&
                            assessment.kind != PageKind.SEARCH_RESULTS &&
                            assessment.kind != PageKind.POPUP)
                }
                humanDelay(1800L, 3000L)
            }
            is PriceEntryResult.UniformPrice -> {
                emit(
                    CollectionState.READING_DETAIL,
                    "全时段统一价，无需点击分时入口",
                    collectedCount,
                    card.name,
                )
                merged = merged.copy(priceTrendTitle = "全时段统一电价")
            }
            is PriceEntryResult.NotFound -> {
                emit(
                    CollectionState.READING_DETAIL,
                    "未找到可点击的价格入口",
                    collectedCount,
                    card.name,
                )
                // No tariff sheet opened; remain on the homepage for the final live-field read.
            }
        }

        }

        merged = captureStationCard(service, detailStationName, merged, timeoutMs = 5000L, maxScrolls = 2)
        if (stopRequested) {
            emit(CollectionState.RETURNING, "已停止，跳过保存", collectedCount, card.name)
            return null
        }

        emit(CollectionState.SAVING, "保存站点: ${merged.stationName}", collectedCount, merged.stationName)
        saveDetail(card, merged, city, district, query, remoteTaskId)
        recordStationCompletedForPacing(merged.stationName)
        humanDelay(900L, 1700L)
        emit(CollectionState.RETURNING, "返回搜索结果", collectedCount, card.name)
        if (stopRequested) return merged
        val backKind = service.freshPageKind(card.name)
        if (backKind == PageKind.DETAIL || backKind == PageKind.PRICE_DETAIL || backKind == PageKind.UNKNOWN) {
            humanDelay(1800L, 3000L)
            backOneLevel(service)
        } else {
            emit(CollectionState.RETURNING, "当前页非详情($backKind)，不再返回", collectedCount, card.name)
        }
        var returned: NodeSnapshot? = null
        repeat(2) {
            if (stopRequested || returned != null) return@repeat
            returned = waitForPage(6500, 650) { root ->
                val kind = PageAssessor.assess(root).kind
                kind == PageKind.SEARCH_RESULTS || kind == PageKind.POPUP
            }
            if (returned == null) {
                val currentKind = service.freshPageKind()
                when (currentKind) {
                    PageKind.SEARCH_RESULTS -> Unit
                    PageKind.POPUP -> dismissPopup(service)
                    PageKind.HOME -> {
                        emit(
                            CollectionState.RETURNING,
                            "回到首页，稍候重新打开搜索列表",
                            collectedCount,
                            card.name,
                        )
                        humanDelay(2500L, 4000L)
                        openSearchFromHome(service, query)
                    }
                    else -> clickBackToSearch(service)
                }
                humanDelay(1800L, 3000L)
            } else if (PageAssessor.assess(returned).kind == PageKind.POPUP) {
                dismissPopup(service)
                returned = null
            }
        }
        if (returned == null) {
            emit(CollectionState.RETURNING, "返回列表失败，稍后重新搜索", collectedCount, card.name)
            humanDelay(5000L, 9000L)
        }
        return merged
    }

    private suspend fun openPriceDetail(
        service: ChargingAccessibilityService,
        stationName: String,
        clickAttempts: Int = 0,
    ): PriceEntryResult {
        if (stopRequested) return PriceEntryResult.NotFound()
        val root = service.freshSnapshot()
        if (root != null && DetailPageClassifier.hasUniformPrice(root)) {
            emit(
                CollectionState.OPENING_PRICE,
                "检测到全时段统一价，无需点击",
                collectedCount,
                stationName,
            )
            AppPreferences.appendLog(context, "检测到全时段统一价，无需点击")
            return PriceEntryResult.UniformPrice
        }
        val hasTrendTitle = root != null &&
            DetailPageClassifier.classify(root).features.getValue("has_price_trend")
        val priceBounds = service.findPriceEntryBounds()
        if (priceBounds != null && !service.isPriceEntrySafelyVisible(priceBounds)) {
            emit(
                CollectionState.OPENING_PRICE,
                "价格入口在屏幕外，先小幅滚动",
                collectedCount,
                stationName,
            )
            return PriceEntryResult.NotFound()
        }
        if (priceBounds == null && hasTrendTitle) {
            emit(
                CollectionState.OPENING_PRICE,
                "检测到24小时价格趋势图，继续小幅滚动查找涨至/降至",
                collectedCount,
                stationName,
            )
            return PriceEntryResult.NotFound()
        }
        if (stopRequested) return PriceEntryResult.NotFound()
        if (clickAttempts >= MAX_PRICE_CLICK_ATTEMPTS) {
            emit(
                CollectionState.OPENING_PRICE,
                "价格入口点击未生效，已达到重试上限",
                collectedCount,
                stationName,
            )
            return PriceEntryResult.NotFound()
        }
        emit(
            CollectionState.OPENING_PRICE,
            "打开分时电价入口: 涨至|降至",
            collectedCount,
            stationName,
        )
        humanDelay(2000L, 3500L)
        if (!service.clickPriceEntry()) {
            return PriceEntryResult.NotFound()
        }
        val snapshot = waitForPage(8000, 750) { root ->
            PageAssessor.assess(root).kind == PageKind.PRICE_DETAIL
        }
        AppPreferences.appendLog(context, if (snapshot != null) "分时电价页已打开" else "点击涨至|降至后未识别到分时电价页")
        if (snapshot != null) return PriceEntryResult.Opened(snapshot)
        if (stopRequested) return PriceEntryResult.NotFound()
        val afterClick = service.snapshot()
        val afterClickKind = if (afterClick != null) PageAssessor.assess(afterClick).kind else PageKind.UNKNOWN
        if (afterClickKind == PageKind.PRICE_DETAIL ||
            afterClickKind == PageKind.UNKNOWN ||
            afterClickKind == PageKind.POPUP
        ) {
            service.globalBack()
            humanDelay(1800L, 3000L)
        }
        return PriceEntryResult.NotFound(entryClicked = true)
    }
    private fun logMissingStationCardBeforeTariff(detail: StationDetail, stationName: String) {
        val missing = StationCardCapturePolicy.missingFields(detail)
        if (missing.isNotEmpty()) {
            AppPreferences.appendLog(context,
                "详情首页缺少${missing.joinToString("、")}，继续查找分时电价: $stationName")
        }
    }

    private fun requireUsableStationResult(detail: StationDetail, stationName: String) {
        val missing = StationCardCapturePolicy.missingFields(detail)
        if (StationCardCapturePolicy.canSave(detail) || detail.pileDetailsComplete) {
            if (missing.isNotEmpty()) {
                AppPreferences.appendLog(context,
                    "保留已采到的有效数据；详情首页缺少${missing.joinToString("、")}: $stationName")
            }
            return
        }
        val message = "详情首页数据不完整（${missing.joinToString("、")}），且未采到有效分时电价，本次未保存: $stationName"
        AppPreferences.appendLog(context, message)
        emit(CollectionState.ERROR, message, collectedCount, stationName)
        throw IncompleteStationCardException(message)
    }

    /** Run before claiming a task so an unrecovered page cannot consume unrelated tasks. */
    suspend fun prepareForRemoteTask() = withContext(Dispatchers.Main.immediate) {
        stopRequested = false
        val service = waitForService() ?: throw IllegalStateException("无障碍服务未连接")
        // If the phone was left on another app after a rest or a remote restart,
        // briefly bring the collector activity forward first.  This gives MIUI a
        // chance to restore the accessibility surface before AMap is opened.
        if (!ensureCollectorHandoff(service, "远程重新开始")) {
            if (stopRequested) throw CancellationException("采集已停止")
            throw IllegalStateException("采集助手前台恢复失败，尚未领取新任务；等待下次恢复")
        }
        if (!restoreSearchSurface(service)) {
            if (stopRequested) throw CancellationException("采集已停止")
            throw IllegalStateException("高德页面恢复失败，尚未领取新任务；等待下次恢复")
        }
    }

    suspend fun recoverAfterCollectionFailure() = withContext(Dispatchers.Main.immediate) {
        if (stopRequested) return@withContext
        val service = ChargingAccessibilityService.current() ?: return@withContext
        emit(CollectionState.RETURNING, "本次采集失败，退出详情并恢复搜索页面", collectedCount, verificationStation)
        restoreSearchSurface(service)
    }

    private suspend fun ensureCollectorHandoff(
        service: ChargingAccessibilityService,
        reason: String,
    ): Boolean {
        // Do not interrupt a live AMap page.  The handoff is only needed when
        // another app/launcher owns the foreground or when the collector itself
        // is already visible and can safely be used as the recovery bridge.
        if (service.isAmapForeground() || service.isCollectorForeground()) return true
        val before = service.currentForegroundPackage() ?: "unknown"
        AppPreferences.appendLog(context, "$reason：检测到前台不是高德/采集助手($before)，先恢复采集助手")
        repeat(2) { attempt ->
            // launchApp contains a bounded wait and a recents fallback. Keep
            // that wait off the accessibility/main dispatcher so a slow MIUI
            // transition cannot freeze the remote-start button itself.
            val launched = withContext(Dispatchers.Default) {
                runCatching { service.launchCollectorApp() }.getOrDefault(false)
            }
            delay(250L)
            if (service.isCollectorForeground()) {
                AppPreferences.appendLog(context, "$reason：采集助手已回到前台，尝试=${attempt + 1}")
                return true
            }
            AppPreferences.appendLog(
                context,
                "$reason：采集助手前台恢复失败，尝试=${attempt + 1}，launch=$launched，当前=${service.currentForegroundPackage() ?: "unknown"}",
            )
            if (attempt == 0) delay(400L)
        }
        return false
    }

    private suspend fun restoreSearchSurface(service: ChargingAccessibilityService): Boolean {
        repeat(5) { attempt ->
            if (stopRequested) return false

            // A stale accessibility root can survive after MIUI has put the
            // collector behind Baidu/another app/the launcher. Never send a
            // global Back to that app: first recover the collector bridge,
            // then open AMap and confirm that AMap really owns the foreground.
            if (!service.isAmapForeground()) {
                if (!ensureCollectorHandoff(service, "页面恢复")) return false
                if (!service.isAmapForeground()) {
                    if (!launchAmapWithConfirmation(service, "页面恢复")) return false
                    delay(800L)
                    return@repeat
                }
            }

            val root = service.freshSnapshot()
            if (root != null) {
                // Check before navigating back or claiming a new task.
                checkPageRisk(root)
                if (AmapNavigationPolicy.isSearchSurface(root)) {
                    if (attempt > 0) AppPreferences.appendLog(context, "已确认恢复到搜索页面")
                    return true
                }
                if (attempt == 4) return false
                if (service.hasAmapAdCloseButton()) {
                    if (!ensureAmapAdClosed(service)) return false
                } else {
                    AppPreferences.appendLog(context, "退出旧详情/弹层，恢复搜索页面 (${attempt + 1}/4)")
                    service.globalBack()
                }
            } else {
                if (!launchAmapWithConfirmation(service, "页面恢复")) return false
            }
            delay(800L)
        }
        return false
    }

    /**
     * launchAmap() performs bounded waits and a recents fallback. Keep those
     * blocking accessibility calls off Dispatchers.Main so a slow MIUI
     * transition cannot freeze the remote restart button or the engine loop.
     */
    private suspend fun launchAmapWithConfirmation(
        service: ChargingAccessibilityService,
        reason: String,
    ): Boolean {
        repeat(2) { attempt ->
            if (service.isAmapForeground()) return true
            val launched = withContext(Dispatchers.Default) {
                runCatching { service.launchAmap() }.getOrDefault(false)
            }
            delay(250L)
            if (service.isAmapForeground()) {
                AppPreferences.appendLog(context, "$reason：已确认高德地图前台，尝试=${attempt + 1}")
                return true
            }
            AppPreferences.appendLog(
                context,
                "$reason：高德地图未能接管前台，尝试=${attempt + 1}，launch=$launched，当前=${service.currentForegroundPackage() ?: "unknown"}",
            )
            if (attempt == 0) delay(500L)
        }
        return false
    }

    private suspend fun saveDetail(
        card: StationCandidate,
        detail: StationDetail,
        city: String,
        district: String,
        query: String,
        remoteTaskId: String,
    ) {
        val stationName = detail.stationName.ifBlank { card.name }
        requireUsableStationResult(detail, stationName)
        val stationId = card.id.ifBlank {
            "amap-" + Integer.toHexString(
                StationNameNormalizer.normalize(stationName).hashCode()
            )
        }
        val now = System.currentTimeMillis()
        val payload = linkedMapOf<String, Any?>(
            "stationName" to stationName,
            "remoteTaskId" to remoteTaskId,
            "sourceStationId" to card.id,
            "requestedStationName" to card.name,
            "sourceAddress" to card.address,
            "sourceLatitude" to card.latitude,
            "sourceLongitude" to card.longitude,
            "tags" to detail.tags,
            "category" to detail.category,
            "facilities" to detail.facilities,
            "businessHours" to detail.businessHours,
            "distance" to detail.distance,
            "duration" to detail.duration,
            "address" to detail.address.ifBlank { card.address },
            "operator" to detail.operator,
            "currentPrice" to detail.currentPrice,
            "stationCardComplete" to StationCardCapturePolicy.isComplete(detail),
            "missingStationCardFields" to StationCardCapturePolicy.missingFields(detail),
            "parkingFee" to detail.parkingFee,
            "occupancyFee" to detail.occupancyFee,
            "favoriteCount" to detail.favoriteCount,
            "viewCount" to detail.viewCount,
            "fastAvailable" to detail.fastAvailable,
            "fastTotal" to detail.fastTotal,
            "fastPower" to detail.fastPower,
            "superAvailable" to detail.superAvailable,
            "superTotal" to detail.superTotal,
            "superPower" to detail.superPower,
            "slowAvailable" to detail.slowAvailable,
            "slowTotal" to detail.slowTotal,
            "slowPower" to detail.slowPower,
            "priceScheduleCapturedAt" to (detail.priceScheduleCapturedAt.takeIf { it > 0 } ?: if (detail.fastPrices.isNotEmpty() || detail.slowPrices.isNotEmpty()) System.currentTimeMillis() else 0L),
            "priceScheduleMode" to if (detail.priceScheduleReused) "REUSED" else "COLLECTED",
            "priceSchedulePlatform" to "AMAP",
            "priceTrendTitle" to detail.priceTrendTitle,
            "fastPrices" to detail.fastPrices,
            "slowPrices" to detail.slowPrices,
            "pileDetailsRequired" to detail.pileDetailsRequired,
            "pileDetailsEntered" to detail.pileDetailsEntered,
            "pileDetailsComplete" to detail.pileDetailsComplete,
            "pileDetailsExpectedTotal" to detail.pileDetailsExpectedTotal,
            "chargingPileCount" to detail.chargingPiles.size,
            "chargingPileTotal" to detail.chargingPileTotal,
            "chargingPiles" to detail.chargingPiles,
            "city" to city,
            "district" to district,
            "searchQuery" to query,
            "latitude" to card.latitude,
            "longitude" to card.longitude,
            "collectedAt" to now,
            "sourcePage" to detail.sourcePage,
            "collectionMode" to detail.collectionMode,
        )
        val resultJson = gson.toJson(payload)
        val task = ScanTaskEntity(
            stationId = stationId,
            name = stationName,
            address = detail.address.ifBlank { card.address },
            latitude = card.latitude,
            longitude = card.longitude,
            payloadJson = resultJson,
            status = "running",
            attempts = 0,
            maxAttempts = 3,
            leaseToken = UUID.randomUUID().toString(),
            leaseExpiresAt = now + 180_000L,
            resultJson = null,
            lastError = "",
            createdAt = now,
            updatedAt = now,
        )
        // The engine builds a durable outbox record here. The authoritative
        // task lease lives on the server, so this synthetic local entity must
        // not be treated as a locally claimed task.
        repository.saveResult(task, resultJson, markLocalTaskSucceeded = false, remoteTaskId = remoteTaskId)
    }

    private suspend fun collectNonformalPileDetails(
        service: ChargingAccessibilityService, detail: StationDetail, stationName: String,
    ): StationDetail {
        val result = collectChargingPileDetailsIfVisible(service, stationName, waitForEntryLoad = true)
            ?: return detail.copy(pileDetailsRequired = true)
        check(result.dialogClosed) { "电桩详情未能关闭，本次任务结束" }
        return detail.copy(
            pileDetailsRequired = true, pileDetailsEntered = result.detail.pileDetailsEntered,
            pileDetailsComplete = result.completed, pileDetailsExpectedTotal = result.detail.pileDetailsExpectedTotal,
            chargingPileTotal = result.detail.chargingPileTotal, chargingPiles = result.detail.chargingPiles,
        )
    }

    private suspend fun collectChargingPileDetailsIfVisible(
        service: ChargingAccessibilityService,
        stationName: String,
        waitForEntryLoad: Boolean = false,
    ): ChargingPileCollectionResult? {
        if (stopRequested) return null
        // AMap may render the detail shell first and add "查看历史空闲" after a
        // short network delay. Give the first attempt one bounded warm-up; the
        // retry remains fast so a truly absent entry does not wait twice.
        if (waitForEntryLoad && !stopRequested) {
            emit(
                CollectionState.READING_DETAIL,
                "等待查看历史空闲入口渲染",
                collectedCount,
                stationName,
            )
            humanDelay(1500L, 2500L)
        }
        val current = service.freshSnapshot() ?: return null
        var dialogSnapshot = current.takeIf(ChargingPileDialogParser::isDialog)

        if (dialogSnapshot == null) {
            var entryBounds = service.findChargingPileHistoryEntryBounds()
            if (entryBounds == null && waitForEntryLoad && !stopRequested) {
                val waitDeadline = System.currentTimeMillis() + 3_500L
                while (entryBounds == null && !stopRequested &&
                    System.currentTimeMillis() < waitDeadline
                ) {
                    delay(350L)
                    entryBounds = service.findChargingPileHistoryEntryBounds()
                }
            }
            if (entryBounds == null) return null
            emit(
                CollectionState.READING_DETAIL,
                "打开查看历史空闲，采集电桩详情",
                collectedCount,
                stationName,
            )
            humanDelay(700L, 1200L)
            if (!service.clickChargingPileHistoryEntry()) {
                AppPreferences.appendLog(context, "查看历史空闲入口点击失败: $entryBounds")
                return null
            }
            dialogSnapshot = waitForPage(10_000, 400) { root ->
                ChargingPileDialogParser.isDialog(root)
            }
            if (dialogSnapshot == null) {
                // The dialog can finish opening just after the last regular
                // poll. Always use a fresh snapshot for this final check.
                dialogSnapshot = service.freshSnapshot()
                    ?.takeIf(ChargingPileDialogParser::isDialog)
            }
            if (dialogSnapshot == null) {
                throw IllegalStateException("点击查看历史空闲后未确认电桩详情，本次任务结束")
            }
        }

        // Seeing the dialog title is not enough: AMap may expose the shell of
        // the dialog before the pile list has rendered. Wait for usable data
        // and for one repeated, stable snapshot before parsing/scrolling.
        var readySnapshot = dialogSnapshot
        var previousReadySignature = ""
        var stableReadyPolls = 0
        val readyDeadline = System.currentTimeMillis() + 12_000L
        while (!stopRequested && System.currentTimeMillis() < readyDeadline) {
            val fresh = service.freshSnapshot()
            if (fresh == null || !ChargingPileDialogParser.isDialog(fresh)) break
            readySnapshot = fresh
            val parsed = ChargingPileDialogParser.parse(fresh)
            val signature = buildPileSignature(parsed)
            val hasUsableContent = parsed.expectedTotal > 0 || parsed.piles.isNotEmpty()
            stableReadyPolls = if (hasUsableContent && signature == previousReadySignature) {
                stableReadyPolls + 1
            } else {
                0
            }
            previousReadySignature = signature
            if (hasUsableContent && stableReadyPolls >= 1) break
            delay(450L)
        }
        dialogSnapshot = readySnapshot
        val initialParsed = ChargingPileDialogParser.parse(dialogSnapshot)
        val contentReady = initialParsed.expectedTotal > 0 || initialParsed.piles.isNotEmpty()
        if (!contentReady) {
            AppPreferences.appendLog(context, "电桩详情弹窗已出现但内容仍未加载完成: $stationName")
        }

        var expectedTotal = 0
        var piles = emptyList<ChargingPileDetail>()
        var previousSignature = ""
        var noProgressScrolls = 0
        var reachedBottom = false
        var activeDialogSnapshot = checkNotNull(dialogSnapshot)
        var dialogClosed = false

        try {
            for (scrollIndex in 0..30) {
                if (stopRequested) break
                val parsed = ChargingPileDialogParser.parse(activeDialogSnapshot)
                expectedTotal = maxOf(expectedTotal, parsed.expectedTotal)
                val beforeCount = piles.size
                piles = ChargingPileDialogParser.merge(piles, parsed.piles)
                val signature = buildPileSignature(parsed)
                noProgressScrolls = if (
                    piles.size == beforeCount &&
                    signature.isNotBlank() &&
                    signature == previousSignature
                ) {
                    noProgressScrolls + 1
                } else {
                    0
                }
                previousSignature = signature

                emit(
                    CollectionState.READING_DETAIL,
                    "读取电桩详情 ${piles.size}/${expectedTotal.takeIf { it > 0 } ?: "?"}",
                    collectedCount,
                    stationName,
                )
                // A known total needs one stable no-op scroll at the bottom;
                // an unknown total needs three unchanged snapshots. Merely
                // seeing the dialog or reaching a failed scroll is not enough.
                val reachedExpectedTotal = expectedTotal > 0 && piles.size >= expectedTotal
                val confirmedAtBottom = reachedExpectedTotal && noProgressScrolls >= 1
                val stableWithoutKnownTotal = expectedTotal <= 0 &&
                    piles.isNotEmpty() && noProgressScrolls >= 3
                if (confirmedAtBottom || stableWithoutKnownTotal) {
                    reachedBottom = true
                    break
                }
                if (scrollIndex >= 30) {
                    reachedBottom = piles.isNotEmpty() && expectedTotal > 0 &&
                        piles.size >= expectedTotal
                    break
                }

                val stillOpen = service.freshSnapshot()
                    ?.let(ChargingPileDialogParser::isDialog)
                    ?: false
                if (!stillOpen || !service.scrollChargingPileDialog()) break
                humanDelay(1100L, 1700L)
                activeDialogSnapshot = service.freshSnapshot()
                    ?.takeIf(ChargingPileDialogParser::isDialog)
                    ?: break
            }
        } catch (error: CancellationException) {
            throw error
        } catch (error: AmapSliderRestartException) {
            throw error
        } catch (error: Throwable) {
            AppPreferences.appendLog(
                context,
                "电桩详情采集异常，继续原流程: ${error.message ?: error.javaClass.simpleName}",
            )
        } finally {
            // Price lookup is not allowed to start until this function has
            // confirmed that the visual dialog is actually gone.
            dialogClosed = closeChargingPileDialogAndReturn(service, stationName)
        }

        val complete = contentReady && reachedBottom && dialogClosed &&
            com.tigercode.evcollector.core.engine.PileDetailsPolicy.isComplete(expectedTotal, piles)
        if (complete) {
            AppPreferences.appendLog(
                context,
                "电桩详情采集完成: ${piles.size}/${expectedTotal.takeIf { it > 0 } ?: "?"}",
            )
        } else {
            AppPreferences.appendLog(
                context,
                "电桩详情采集未完成: ${piles.size}/${expectedTotal.takeIf { it > 0 } ?: "?"}, " +
                    "bottom=$reachedBottom closed=$dialogClosed",
            )
        }
        return ChargingPileCollectionResult(
            detail = StationDetail(
                stationName = stationName,
                pileDetailsRequired = true,
                pileDetailsEntered = true,
                pileDetailsComplete = complete,
                pileDetailsExpectedTotal = expectedTotal,
                chargingPileTotal = expectedTotal,
                chargingPiles = piles,
            ),
            completed = complete,
            dialogClosed = dialogClosed,
        )
    }

    private fun buildPileSignature(snapshot: com.tigercode.evcollector.core.model.ChargingPileDialogSnapshot): String =
        "${snapshot.expectedTotal}:" +
            snapshot.piles.joinToString("|") {
                "${it.deviceId}:${it.filledFieldCount}:${it.chargingType}:${it.ratedPower}:" +
                    "${it.ratedCurrent}:${it.ratedVoltage}:${it.status}"
            }

    private suspend fun closeChargingPileDialogAndReturn(
        service: ChargingAccessibilityService,
        stationName: String,
    ): Boolean {
        // Do not trust the cached accessibility tree here. It can still
        // describe the pre-close state while the dialog is animating.
        val snapshot = service.freshSnapshot()
        if (snapshot == null || !ChargingPileDialogParser.isDialog(snapshot)) return true

        emit(
            CollectionState.READING_DETAIL,
            "关闭电桩详情，继续站点采集",
            collectedCount,
            stationName,
        )
        val clicked = service.closeChargingPileDialog()
        if (!clicked) {
            AppPreferences.appendLog(context, "关闭电桩详情按钮点击失败，改用返回键: $stationName")
            service.globalBack()
        }
        if (stopRequested) return false

        val closed = waitForPage(5000, 300) { root ->
            !ChargingPileDialogParser.isDialog(root)
        }
        if (closed != null) {
            // Avoid racing the exit animation. Confirm with a fresh tree after
            // the animation, rather than relying on the cached snapshot.
            humanDelay(900L, 1500L)
            val stillOpen = service.freshSnapshot()
                ?.let(ChargingPileDialogParser::isDialog)
                ?: false
            if (!stillOpen) {
                AppPreferences.appendLog(context, "电桩详情弹窗已确认关闭: $stationName")
                return true
            }
        }

        // A close click can be swallowed while the dialog is rendering. Use
        // one back-key fallback, then require a fresh snapshot to prove that
        // the overlay is gone before allowing price lookup.
        val stillOpen = service.freshSnapshot()
            ?.let(ChargingPileDialogParser::isDialog)
            ?: false
        if (stillOpen) {
            AppPreferences.appendLog(context, "电桩详情弹窗仍未关闭，使用返回键重试: $stationName")
            service.globalBack()
            humanDelay(900L, 1400L)
        }
        val finalOpen = service.freshSnapshot()
            ?.let(ChargingPileDialogParser::isDialog)
            ?: false
        val confirmedClosed = !finalOpen
        AppPreferences.appendLog(
            context,
            if (confirmedClosed) {
                "电桩详情弹窗已确认关闭: $stationName"
            } else {
                "电桩详情弹窗关闭确认失败: $stationName"
            },
        )
        return confirmedClosed
    }

    private suspend fun ensureAmapAdClosed(service: ChargingAccessibilityService): Boolean {
        if (!service.hasAmapAdCloseButton()) return true

        AppPreferences.appendLog(context, "检测到高德广告弹窗，尝试关闭")
        repeat(3) { attempt ->
            if (service.closeAmapAdIfPresent()) {
                repeat(10) {
                    delay(180L)
                    if (!service.hasAmapAdCloseButton()) {
                        AppPreferences.appendLog(
                            context,
                            "高德广告已确认关闭(${attempt + 1}/3)",
                        )
                        return true
                    }
                }
            }
            // The coupon close control can be visible for a short time and
            // can swallow the first gesture, so keep a short settle delay
            // before both retries.
            delay(350L)
        }

        AppPreferences.appendLog(context, "高德广告关闭失败，暂停当前页面操作")
        return false
    }

    private suspend fun dismissPopup(service: ChargingAccessibilityService) {
        // This promotional overlay is not a standard Android dialog and has
        // no text button such as "我知道了". Handle it before the generic
        // popup fallback so we never continue behind its full-screen mask.
        if (service.hasAmapAdCloseButton()) {
            ensureAmapAdClosed(service)
            return
        }
        val keywords = listOf(
            "我知道了",
            "暂不更新",
            "以后再说",
            "仅在使用中允许",
            "使用应用时允许",
            "始终允许",
            "同意",
            "取消",
        )
        for (keyword in keywords) {
            if (stopRequested) break
            service.clickNodeByText(keyword)
            humanDelay(900L, 1600L)
            val snapshot = service.snapshot() ?: continue
            if (PageAssessor.assess(snapshot).kind != PageKind.POPUP) return
        }
        service.globalBack()
        humanDelay(1000L, 1800L)
    }

    private suspend fun waitForSearchResults(
        service: ChargingAccessibilityService,
        query: String,
        expectedAddress: String = "",
    ): NodeSnapshot? {
        repeat(2) { attempt ->
            if (attempt > 0) {
                if (stopRequested) return null
                logSearchEntryFailure(service, query, "首次等待超时")
                emit(CollectionState.SCANNING_RESULTS, "搜索页未就绪，在当前任务内恢复并重新提交", collectedCount, query)
                recoverSearchResults(service, query)
            }
            var snapshot = waitForPage(15000, 850) { root ->
                isConfirmedSearchResults(root, query, expectedAddress) ||
                    PageAssessor.assess(root).kind == PageKind.POPUP
            }
            if (snapshot != null && PageAssessor.assess(snapshot).kind == PageKind.POPUP) {
                dismissPopup(service)
                snapshot = waitForPage(12000, 800) { root ->
                    isConfirmedSearchResults(root, query, expectedAddress)
                }
            }
            if (snapshot != null) return snapshot
        }
        return null
    }

    private suspend fun waitForService(timeoutMs: Long = 10_000L): ChargingAccessibilityService? {
        emit(CollectionState.WAITING_SERVICE, "等待无障碍服务连接", collectedCount, "")
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val service = ChargingAccessibilityService.current()
            if (service != null) return service
            delay(250)
        }
        return null
    }

    private suspend fun waitForPage(
        timeoutMs: Long,
        intervalMs: Long,
        predicate: (NodeSnapshot) -> Boolean,
    ): NodeSnapshot? {
        var deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (stopRequested) return null
            val service = ChargingAccessibilityService.current()
            if (service != null) {
                val snapshot = service.snapshot()
                if (snapshot != null) {
                    val checked = checkPageRisk(snapshot)
                    if (stopRequested) return null
                    if (checked !== snapshot) deadline = System.currentTimeMillis() + timeoutMs
                    if (predicate(checked)) return checked
                }
                val fresh = service.freshSnapshot()
                if (fresh != null) {
                    val checked = checkPageRisk(fresh)
                    if (stopRequested) return null
                    if (checked !== fresh) deadline = System.currentTimeMillis() + timeoutMs
                    if (predicate(checked)) return checked
                }
            }
            delay(intervalMs)
        }
        return null
    }

    private fun buildQuery(city: String, district: String, keyword: String): String {
        if (keyword.isNotBlank()) return keyword.trim()
        if (district.isNotBlank()) {
            return if (city.isNotBlank()) "${city}${district}重卡充电站" else "${district}重卡充电站"
        }
        if (city.isNotBlank()) return "${city}重卡充电站"
        return "重卡充电站"
    }

    private fun cardFingerprint(card: StationCandidate): String =
        StationNameNormalizer.normalize(card.name)

    private suspend fun scrollResultsDown(
        service: ChargingAccessibilityService,
        root: NodeSnapshot,
        query: String,
        conservative: Boolean = true,
    ): Boolean {
        if (!ensureAmapAdClosed(service)) {
            AppPreferences.appendLog(context, "广告弹窗未能关闭，禁止执行搜索结果滑动: $query")
            return false
        }
        // The search editor can leave result-card nodes in the accessibility
        // tree while the keyboard is open. Never swipe that state: a full
        // screen gesture hits the IME (including the '%' key) rather than the
        // AMap result list.
        if (!isConfirmedSearchResults(root, query)) {
            AppPreferences.appendLog(context, "搜索尚未提交，禁止滑动: $query")
            return false
        }
        val viewport = StationMatcher.listViewport(root)
        val beforeFingerprints = if (conservative) {
            StationMatcher.visibleStationCards(root)
                .map(::cardFingerprint)
                .toSet()
        } else {
            emptySet()
        }
        val recommendedDistance = if (conservative) {
            StationMatcher.recommendedScrollDistance(root)
        } else {
            null
        }
        var dispatched = if (viewport != null) {
            service.scrollWithin(viewport, recommendedDistance)
        } else {
            // Only use the full-screen fallback after the submitted-result
            // guard above has passed; it is unsafe while the keyboard is open.
            service.scrollForward()
        }
        if (!dispatched) {
            humanDelay(350L, 800L)
            dispatched = if (viewport != null) {
                service.scrollWithin(viewport, recommendedDistance)
            } else {
                service.scrollForward()
            }
        }
        if (dispatched) {
            AppPreferences.appendLog(
                context,
                if (conservative) {
                    "本机扫描列表小步滚动 distance=${recommendedDistance ?: "fallback"}: " +
                        "${beforeFingerprints.size} 个可见站点"
                } else {
                    "目标站点搜索列表滚动: $query"
                },
            )
            humanDelay(if (conservative) 750L else 900L, if (conservative) 1050L else 1500L)

            if (conservative && viewport != null && beforeFingerprints.size >= 2) {
                val after = service.freshSnapshot()
                if (after != null &&
                    PageAssessor.assess(after).kind == PageKind.SEARCH_RESULTS
                ) {
                    val afterFingerprints = StationMatcher.visibleStationCards(after)
                        .map(::cardFingerprint)
                        .toSet()
                    val hasOverlap = beforeFingerprints.any { it in afterFingerprints }
                    if (afterFingerprints.isNotEmpty() && !hasOverlap && !isListEnd(after)) {
                        // A device/AMap combination may still turn a short
                        // gesture into a fling. Reverse the same small step
                        // once to restore an overlap anchor before the caller
                        // chooses the next unseen card.
                        val correction = recommendedDistance ?: 320
                        AppPreferences.appendLog(
                            context,
                            "滚动后未保留列表重叠卡片，执行一次反向校正 distance=$correction: $query",
                        )
                        service.scrollWithin(viewport, -correction)
                        humanDelay(650L, 900L)
                    }
                }
            }
        }
        return dispatched
    }

    private fun backOneLevel(service: ChargingAccessibilityService) {
        if (!service.clickBackButton()) {
            service.globalBack()
        }
    }

    private suspend fun openSearchFromHome(service: ChargingAccessibilityService, query: String) {
        if (openSearchViaSearchBar(service, query)) return
        AppPreferences.appendLog(context, "搜索框入口未生效，深链兜底: $query")
        service.openAmapSearch(query)
        humanDelay(2500L, 4000L)
    }

    private suspend fun openSearchViaSearchBar(
        service: ChargingAccessibilityService,
        query: String,
    ): Boolean {
        if (stopRequested) return false
        if (!ensureAmapAdClosed(service)) return false
        if (!restoreSearchSurface(service)) return false
        val current = service.freshSnapshot()
        if (current != null && isConfirmedSearchResults(current, query)) return true

        var inputReady = current?.let { SearchEntryPolicy.searchEditor(it) != null } == true
        for (attempt in 1..2) {
            if (inputReady || stopRequested) break
            if (!ensureAmapAdClosed(service)) return false
            val clicked = service.clickNodeByViewId(
                "com.autonavi.minimap:id/maphome_searchbar_bg"
            ) || service.clickNodeByRegex("搜索框|搜索地点") || service.clickTopSearchBar()
            if (!clicked) {
                AppPreferences.appendLog(context, "搜索入口未找到($attempt/2): $query")
            }
            // Gesture dispatch only confirms delivery, not that the editor has
            // appeared. Wait for the actual enabled input on slower phones.
            inputReady = waitForPage(4500L, 250L) { root ->
                SearchEntryPolicy.searchEditor(root) != null
            } != null
            if (!inputReady && !stopRequested) {
                AppPreferences.appendLog(context, "搜索输入框尚未就绪($attempt/2)，重新打开: $query")
            }
        }
        if (stopRequested || !inputReady) return false
        if (!service.focusSearchInput()) {
            AppPreferences.appendLog(context, "搜索输入框聚焦失败，深链切换搜索: $query")
            return false
        }
        humanDelay(350L, 650L)

        var written = false
        for (attempt in 0 until 2) {
            if (service.setFocusedText(query)) {
                humanDelay(250L, 500L)
                val inputSnapshot = service.freshSnapshot()
                written = inputSnapshot != null && SearchEntryPolicy.hasQueryEditor(inputSnapshot, query)
                if (written) break
                val actual = inputSnapshot?.let(::searchBoxQuery).orEmpty()
                AppPreferences.appendLog(
                    context,
                    "搜索词校验不一致(${attempt + 1}/2): expected=$query actual=$actual",
                )
                if (attempt == 0) {
                    service.focusSearchInput()
                    humanDelay(300L, 600L)
                }
            }
        }
        if (!written) {
            AppPreferences.appendLog(context, "搜索词写入失败，深链切换搜索: $query")
            return false
        }
        humanDelay(500L, 800L)
        for (attempt in 1..2) {
            if (stopRequested) return false
            val submitted = service.clickSearchSubmitButton() || service.clickNodeByRegex("^搜索$")
            if (!submitted) {
                AppPreferences.appendLog(context, "搜索按钮未生效($attempt/2): $query")
            }
            val result = waitForPage(5000L, 250L) { root ->
                isConfirmedSearchResults(root, query) ||
                    PageAssessor.assess(root).kind == PageKind.POPUP
            }
            if (result != null) return true
            if (stopRequested) return false
            val root = service.freshSnapshot()
            // Only resubmit the verified query; never press Search against a
            // different station or use stale list cards under an active input.
            if (root == null || !SearchEntryPolicy.hasQueryEditor(root, query)) break
            AppPreferences.appendLog(context, "仍停在搜索输入页($attempt/2)，重新提交当前站名: $query")
        }
        logSearchEntryFailure(service, query, "提交搜索")
        return false
    }

    private fun logSearchEntryFailure(service: ChargingAccessibilityService, query: String, stage: String) {
        val root = service.freshSnapshot()
        AppPreferences.appendLog(context,
            "搜索页面未就绪[$stage]: kind=${root?.let { PageAssessor.assess(it).kind }} " +
                "editor=${root?.let { SearchEntryPolicy.searchEditor(it) != null }} " +
                "focused=${root?.let(::hasFocusedSearchInput)} " +
                "actual=${root?.let(::searchBoxQuery)} expected=$query")
    }

    private fun isConfirmedSearchResults(root: NodeSnapshot, query: String, expectedAddress: String = ""): Boolean =
        SearchEntryPolicy.isConfirmedSearchResults(root, query, expectedAddress)

    private fun hasFocusedSearchInput(root: NodeSnapshot): Boolean =
        SearchEntryPolicy.hasFocusedSearchInput(root)

    private fun searchBoxQuery(root: NodeSnapshot): String? = SearchEntryPolicy.searchBoxQuery(root)

    private fun searchQueryMatches(root: NodeSnapshot, query: String): Boolean =
        SearchEntryPolicy.queryMatches(root, query)

    private suspend fun recoverSearchResults(service: ChargingAccessibilityService, query: String) {
        if (!restoreSearchSurface(service)) return
        when (service.freshPageKind()) {
            PageKind.SEARCH_RESULTS -> {
                val snapshot = service.freshSnapshot()
                if (snapshot != null && isConfirmedSearchResults(snapshot, query)) return
                if (!openSearchViaSearchBar(service, query)) service.openAmapSearch(query)
            }
            PageKind.POPUP -> dismissPopup(service)
            PageKind.HOME -> openSearchFromHome(service, query)
            else -> {
                // UNKNOWN is also used by AMap's native editor/suggestion page.
                // Continue typing/submitting there rather than backing out.
                if (!openSearchViaSearchBar(service, query)) service.openAmapSearch(query)
            }
        }
    }

    private fun clickBackToSearch(service: ChargingAccessibilityService) {
        backOneLevel(service)
    }

    private suspend fun ensureListTop(service: ChargingAccessibilityService, root: NodeSnapshot) {
        val pageText = collectPageText(root)
        if ("展开列表" in pageText || "扫码充电补贴" in pageText) return
        val viewportTop = StationMatcher.listViewport(root)?.top ?: 0
        val topY = StationMatcher.visibleStationCards(root).minOfOrNull { it.bounds?.top ?: 0 } ?: 0
        if (topY <= viewportTop + 52) return
        repeat(3) {
            service.scrollSmallUp()
            humanDelay(450L, 900L)
            val snapshot = service.snapshot() ?: return
            val nextViewportTop = StationMatcher.listViewport(snapshot)?.top ?: viewportTop
            val nextTop = StationMatcher.visibleStationCards(snapshot).minOfOrNull { it.bounds?.top ?: 0 } ?: 0
            if (nextTop <= nextViewportTop + 52) return
        }
    }

    private fun isListLoading(root: NodeSnapshot): Boolean =
        listLoadingKeywords.any { it in collectPageText(root) }

    private fun isListEnd(root: NodeSnapshot): Boolean =
        listEndKeywords.any { it in collectPageText(root) }

    private fun mergePricePeriods(
        existing: List<PricePeriod>,
        incoming: List<PricePeriod>,
    ): List<PricePeriod> {
        if (incoming.isEmpty()) return existing
        if (existing.isEmpty()) return incoming
        val byKey = existing.associateBy { priceKey(it) }.toMutableMap()
        for (period in incoming) {
            val key = priceKey(period)
            val current = byKey[key]
            byKey[key] = if (current == null) {
                period
            } else {
                PricePeriod(
                    time = current.time.ifEmpty { period.time },
                    totalPrice = current.totalPrice.ifEmpty { period.totalPrice },
                    elecFee = current.elecFee.ifEmpty { period.elecFee },
                    serviceFee = current.serviceFee.ifEmpty { period.serviceFee },
                    tag = current.tag.ifEmpty { period.tag },
                )
            }
        }
        return byKey.values.toList()
    }

    private fun priceKey(period: PricePeriod): String =
        period.time.ifBlank { period.tag.ifBlank { "${period.totalPrice}|${period.elecFee}|${period.serviceFee}" } }



    /**
     * Wait before claiming/touching the next station. The state is persisted so
     * restarting the service does not accidentally erase an active cooldown.
     */
    suspend fun awaitReadyForNextTask() {
        val nowMs = System.currentTimeMillis()
        if (batchCooldownUntilMs <= 0L) return
        if (batchCooldownUntilMs <= nowMs) {
            resetBatchCycle()
            return
        }

        val initialRemainingMs = batchCooldownUntilMs - nowMs
        emit(
            CollectionState.PAUSED,
            "批次限速暂停中，剩余约 ${minutesRoundedUp(initialRemainingMs)} 分钟",
            collectedCount,
            "",
        )
        var lastProgressMinute = minutesRoundedUp(initialRemainingMs)
        while (!stopRequested) {
            val remainingMs = batchCooldownUntilMs - System.currentTimeMillis()
            if (remainingMs <= 0L) break
            delay(minOf(remainingMs, 30_000L))
            val remainingMinute = minutesRoundedUp(
                batchCooldownUntilMs - System.currentTimeMillis(),
            )
            if (remainingMinute <= 1 || lastProgressMinute - remainingMinute >= 5) {
                lastProgressMinute = remainingMinute
                emit(
                    CollectionState.PAUSED,
                    "批次限速暂停中，剩余约 $remainingMinute 分钟",
                    collectedCount,
                    "",
                )
            }
        }
        if (!stopRequested) {
            resetBatchCycle()
            emit(
                CollectionState.SCANNING_RESULTS,
                "批次限速暂停结束，继续领取和采集任务",
                collectedCount,
                "",
            )
        }
    }

    /**
     * 冷却截止时间交给前台服务注册系统 Alarm，避免 MIUI 在息屏后冻结协程定时器。
     */
    fun batchCooldownEndAt(): Long = batchCooldownUntilMs

    private suspend fun awaitDetailEntryPermit(stationName: String): Boolean {
        while (!stopRequested) {
            val nowMs = System.currentTimeMillis()
            replaceDetailEntryHistory(
                CollectionPacingPolicy.pruneDetailEntries(detailEntryTimes, nowMs),
            )
            val requiredDelayMs = CollectionPacingPolicy.requiredDetailDelayMs(
                timestamps = detailEntryTimes,
                nowMs = nowMs,
            )
            if (requiredDelayMs <= 0L) break
            emit(
                CollectionState.PAUSED,
                "详情访问窗口已达安全上限，等待 ${secondsRoundedUp(requiredDelayMs)} 秒",
                collectedCount,
                stationName,
            )
            if (!delayWhileRunning(requiredDelayMs)) return false
        }
        if (stopRequested) return false

        detailEntryTimes.addLast(System.currentTimeMillis())
        persistPacingState()
        return true
    }

    private fun recordStationCompletedForPacing(stationName: String) {
        batchCompletedCount += 1
        if (batchCooldownUntilMs <= 0L && batchCompletedCount >= batchTarget) {
            val cooldownMs = randomLongInclusive(batchCooldownMinMs, batchCooldownMaxMs)
            batchCooldownUntilMs = System.currentTimeMillis() + cooldownMs
            emit(
                CollectionState.PAUSED,
                "本批次已采集 $batchCompletedCount 个站点，当前站点收尾后暂停 " +
                    "${minutesRoundedUp(cooldownMs)} 分钟",
                collectedCount,
                stationName,
            )
        }
        persistPacingState()
    }

    private suspend fun delayWhileRunning(durationMs: Long): Boolean {
        var remainingMs = durationMs.coerceAtLeast(0L)
        while (remainingMs > 0L) {
            if (stopRequested) return false
            val stepMs = minOf(remainingMs, 1_000L)
            delay(stepMs)
            remainingMs -= stepMs
        }
        return !stopRequested
    }

    private fun resetBatchCycle() {
        batchCompletedCount = 0
        batchTarget = Random.nextInt(batchTargetMin, batchTargetMax + 1)
        batchCooldownUntilMs = 0L
        persistPacingState()
    }

    private fun persistPacingState(nowMs: Long = System.currentTimeMillis()) {
        replaceDetailEntryHistory(
            CollectionPacingPolicy.pruneDetailEntries(detailEntryTimes, nowMs),
        )
        AppPreferences.savePacingState(
            context = context,
            detailEntryTimes = detailEntryTimes,
            batchCompletedCount = batchCompletedCount,
            batchTarget = batchTarget,
            cooldownUntilMs = batchCooldownUntilMs,
        )
    }

    private fun replaceDetailEntryHistory(entries: Collection<Long>) {
        detailEntryTimes.clear()
        detailEntryTimes.addAll(entries)
    }

    private fun randomLongInclusive(minMs: Long, maxMs: Long): Long =
        if (maxMs <= minMs) minMs else Random.nextLong(minMs, maxMs + 1L)

    private fun minutesRoundedUp(durationMs: Long): Long =
        (durationMs.coerceAtLeast(0L) + 59_999L) / 60_000L

    private fun secondsRoundedUp(durationMs: Long): Long =
        (durationMs.coerceAtLeast(0L) + 999L) / 1_000L

    private suspend fun humanDelay(baseMs: Long, maxMs: Long = (baseMs * 1.25).toLong()) {
        val span = (maxMs - baseMs).coerceAtLeast(50L)
        delay(baseMs + Random.nextLong(0, span + 1))
    }

    private fun checkPageRisk(root: NodeSnapshot): NodeSnapshot {
        if (stopRequested) throw CancellationException("采集已停止")
        val pageText = collectPageText(root)
        val rateLimit = AmapSliderRestartPolicy.rateLimitPhrase(pageText)
        if (rateLimit != null || AmapSliderRestartPolicy.isSliderChallenge(pageText)) {
            stopRequested = true
            val error = AmapSliderRestartException(rateLimit ?: "滑块验证", rateLimited = rateLimit != null)
            val message = error.message.orEmpty()
            AppPreferences.setRemoteStatus(context, "高德地图恢复", message)
            AppPreferences.appendLog(context, message)
            emit(CollectionState.STOPPED, message, collectedCount, verificationStation)
            throw error
        }
        val verificationPhrase = HumanVerificationDetector.find(pageText)
        if (verificationPhrase != null) stopForHumanVerification(verificationPhrase, pageText)
        return root
    }

    private fun beginVerificationStation(stationName: String) {
        verificationStation = stationName
    }

    private fun stopForHumanVerification(
        phrase: String,
        pageText: String,
    ): Nothing {
        // Leave the challenge visible for the operator and require a manual restart.
        stopRequested = true
        AppPreferences.setScanning(context, false)
        val message = "检测到人机验证($phrase)，本机已暂停；请手动完成验证后点击开始采集"
        AppPreferences.setRemoteStatus(context, "人机验证，等待人工处理", message)
        emit(CollectionState.STOPPED, message, collectedCount, "")
        AppPreferences.appendLog(context, message)
        throw HumanVerificationException(
            phrase = phrase,
            pageExcerpt = pageText.replace(whitespaceRegex, " ").take(300),
        )
    }

    private suspend fun returnToSearchList(service: ChargingAccessibilityService) {
        repeat(3) {
            val snapshot = service.snapshot() ?: service.freshSnapshot()
            if (snapshot != null && PageAssessor.assess(snapshot).kind == PageKind.SEARCH_RESULTS) {
                return
            }
            service.globalBack()
            humanDelay(700L, 1200L)
        }
    }

    private fun isNetworkErrorPage(root: NodeSnapshot): Boolean =
        NetworkErrorDetector.find(collectPageText(root)) != null

    private fun isLoadedStationDetail(
        root: NodeSnapshot,
        expectedStation: String,
    ): Boolean {
        if (isNetworkErrorPage(root)) return false
        val assessment = PageAssessor.assess(root, expectedStation)
        val looksLikeDetail = assessment.kind == PageKind.DETAIL ||
            (
                assessment.expectedStationVisible &&
                    assessment.kind != PageKind.SEARCH_RESULTS &&
                    assessment.kind != PageKind.POPUP
                )
        if (!looksLikeDetail) return false

        val detail = DetailParser.parse(root)
        val substantiveFieldCount = listOf(
            detail.businessHours,
            detail.address,
            detail.currentPrice,
            detail.parkingFee,
            detail.occupancyFee,
            detail.fastAvailable,
            detail.superAvailable,
            detail.slowAvailable,
        ).count { it.isNotBlank() } +
            detail.facilities.size +
            detail.fastPrices.size +
            detail.slowPrices.size +
            detail.chargingPiles.size
        return detail.filledFieldCount >= 3 && substantiveFieldCount > 0
    }

    private suspend fun recoverDetailNetworkError(
        service: ChargingAccessibilityService,
        stationName: String,
    ): NodeSnapshot? {
        emit(
            CollectionState.OPENING_DETAIL,
            "详情页网络异常，点击刷新重试: $stationName",
            collectedCount,
            stationName,
        )

        repeat(2) {
            val current = service.snapshot() ?: service.freshSnapshot()
            if (current == null) {
                humanDelay(800L, 1500L)
                return@repeat
            }
            val checked = checkPageRisk(current)
            if (!isNetworkErrorPage(checked)) return checked

            val clicked = service.clickNodeByText("刷新重试")
            AppPreferences.appendLog(
                context,
                "详情页网络异常，刷新重试点击=$clicked: $stationName",
            )
            humanDelay(1800L, 2800L)
            val loaded = waitForPage(14000, 700) { root ->
                isLoadedStationDetail(root, stationName)
            }
            if (loaded != null) return loaded
        }
        return null
    }

    private fun emit(
        state: CollectionState,
        message: String,
        stationCount: Int,
        currentStation: String,
    ) {
        monitorStep = when (state) {
            CollectionState.OPENING_AMAP -> "OPEN_MAP"
            CollectionState.SCANNING_RESULTS -> "SEARCH"
            CollectionState.OPENING_DETAIL -> "OPEN_DETAIL"
            CollectionState.READING_DETAIL -> "READ_DETAIL"
            CollectionState.OPENING_PRICE, CollectionState.READING_PRICE -> "PRICE"
            CollectionState.SAVING -> "SAVING"
            CollectionState.RETURNING -> "RETURNING"
            else -> ""
        }
        AppPreferences.appendLog(context, message)
        listeners.forEach { listener ->
            listener.onEvent(state, message, stationCount, currentStation)
        }
    }
}
