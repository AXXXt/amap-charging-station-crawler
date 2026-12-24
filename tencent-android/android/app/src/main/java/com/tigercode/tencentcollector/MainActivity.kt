package com.tigercode.tencentcollector

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.widget.*
import org.json.JSONObject
import java.io.File
import java.lang.ref.WeakReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity: Activity() {
    companion object {
        @Volatile private var visible=WeakReference<MainActivity>(null)
        internal val resumed get()=visible.get()
    }
    private val main=Handler(Looper.getMainLooper())
    private val catalog by lazy { catalog() }
    private val ink=Color.WHITE
    private val muted=Color.rgb(174,177,184)
    private val blue=Color.rgb(109,177,244)
    private val bg=Color.rgb(23,23,25)
    private lateinit var content: LinearLayout
    private lateinit var progress: TextView
    private lateinit var preview: TextView
    private lateinit var station: AutoCompleteTextView
    private lateinit var count: EditText
    private lateinit var start: Button
    private lateinit var highFrequency: Button
    private lateinit var tasks: Button
    private lateinit var stop: Button
    private lateinit var settings: Button
    private lateinit var export: Button
    private lateinit var connect: Button
    private var exportFolder:String?=null
    private var exporting=false
    // Do not restore an outstanding screen-consent request after activity/process recreation.
    private var afterConsent: (() -> Unit)?=null
    private fun dp(i:Int)=(resources.displayMetrics.density*i+.5f).toInt()
    private fun label(t:String,size:Int=14,color:Int=muted,bold:Boolean=false)=TextView(this).apply {
        setTextColor(color);text=t;textSize=size.toFloat();setLineSpacing(dp(3).toFloat(),1f)
        if (bold) setTypeface(typeface,Typeface.BOLD)
    }
    private fun button(t:String,action:()->Unit)=Button(this).apply {
        text=t;isAllCaps=false;textSize=16f;setTextColor(ink);minHeight=dp(48)
        background=GradientDrawable().apply { setColor(Color.rgb(33,32,35));cornerRadius=dp(6).toFloat();setStroke(dp(1),Color.rgb(58,58,62)) }
        setOnClickListener { action() }
    }
    private fun add(v:View,margin:Int=12) {
        content.addView(v,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(margin) })
    }
    private fun rule() { content.addView(View(this).apply { setBackgroundColor(Color.rgb(58,58,62)) },LinearLayout.LayoutParams(-1,dp(1)).apply { topMargin=dp(20) }) }
    private fun toast(t:String)=Toast.makeText(this,t,Toast.LENGTH_LONG).show()
    private fun index()=station.text.toString().substringBefore("  ").trim().toIntOrNull()?.takeIf { it in 1..catalog.size }
    private fun describe(i:Int):String {
        val row=catalog[i-1]
        return "${row.optString("city")}  ${row.optString("district")}\n${row.getString("station_name")}"
    }
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        exportFolder=state?.getString("export")
        val scroll=ScrollView(this).apply { setBackgroundColor(bg);isFillViewport=true }
        content=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL; setPadding(dp(22),dp(20),dp(22),dp(36));isFocusableInTouchMode=true }
        if (Build.VERSION.SDK_INT>=30) scroll.setOnApplyWindowInsetsListener { v,ins ->
            val inset=ins.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            v.setPadding(inset.left,inset.top,inset.right,inset.bottom);ins
        }
        scroll.addView(content);setContentView(scroll)
        val header=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
        header.addView(ImageView(this).apply {setImageResource(R.drawable.station)},LinearLayout.LayoutParams(dp(30),dp(30)))
        header.addView(label("  腾讯站点采集",22,ink,true),LinearLayout.LayoutParams(0,-2,1f))
        header.addView(label(if(catalog.isEmpty()) "任务版" else "本地 ${catalog.size} 站",14))
        add(header,4)
        connect=button("") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        connect.setTextColor(blue);add(connect,20)
        if (Build.VERSION.SDK_INT==29) add(label("Android 10：每次开始前需确认系统屏幕共享。仅按需识别腾讯地图，不保存图片。可从通知栏停止采集。",13),8)
        rule();add(label("任务站点补采",16,ink,true),18)
        add(label("高德、百度已采到的数据先入库，这里只补缺少的分时电价或电桩状态。请勿与同机其他采集同时运行。",13),5)
        tasks=button("开始任务站点采集") {
            when {
                CollectorService.running.get() -> return@button
                !prefs().contains("apiToken") -> configure(true)
                else -> launchTasks()
            }
        }
        tasks.setTextColor(bg);tasks.backgroundTintList=android.content.res.ColorStateList.valueOf(blue);add(tasks,12)
        highFrequency=button("高频采集 · 5公里竞品（腾讯补缺）") {
            if (CollectorService.running.get()) return@button
            if (!prefs().contains("apiToken")) configure(true,true) else launchTasks(true)
        };add(highFrequency,6)
        add(label("高频采集可在本页持续等待，有新任务时自动打开腾讯地图。采集中切回本页会暂停操作，返回地图后继续。请接好电源，保持解锁。",13),6)
        stop=button("停止采集") {
            if (CollectorService.running.get()) {
                CollectorService.stop()
                updateControls()
            }
        }
        stop.setTextColor(Color.rgb(255,126,137));add(stop,8)
        settings=button("任务服务设置") { configure(false) };add(settings,6)
        add(label("任务模式只回传匹配站名和补采数据。如需停止，请切回本应用点“停止采集”。",13),8)
        progress=label("",15);add(progress,12)
        rule();add(label(if (catalog.isEmpty()) "未附本地站表，不影响任务补采" else "本地采集 · 起始站点",14,ink,true),20)
        preview=label("",15)
        station=AutoCompleteTextView(this).apply {
            hint="输入序号或站名，点选候选站"; threshold=1;setSingleLine();setTextColor(ink);textSize=17f
            val entries=catalog.mapIndexed { i, row -> "${i+1}  ${row.getString("station_name")}  ${row.optString("district")}" }
            setAdapter(object : ArrayAdapter<String>(this@MainActivity,android.R.layout.simple_dropdown_item_1line,entries.toMutableList()) {
                private val search=object: Filter() {
                    override fun performFiltering(constraint:CharSequence?):FilterResults {
                        val q=constraint?.toString().orEmpty().trim().replace('雲','云')
                        val matches=entries.filter { if (q.toIntOrNull()!=null) it.startsWith(q) else it.replace('雲','云').contains(q,true) }
                        return FilterResults().apply { values=matches;count=matches.size }
                    }
                    override fun publishResults(constraint:CharSequence?,results:FilterResults) {
                        setNotifyOnChange(false);clear();addAll((results.values as List<*>).filterIsInstance<String>())
                        notifyDataSetChanged()
                    }
                }
                override fun getFilter():Filter=search
            })
            addTextChangedListener(object:android.text.TextWatcher {
                override fun afterTextChanged(t:android.text.Editable?) { preview.text=index()?.let { describe(it) } ?: "请输入有效序号，或从候选列表中点选" }
                override fun beforeTextChanged(s:CharSequence?,st:Int,n:Int,a:Int) {}
                override fun onTextChanged(s:CharSequence?,st:Int,b:Int,n:Int) {}
            })
        }
        station.setText((state?.getString("station") ?: prefs().getInt("next",1).coerceIn(1,catalog.size.coerceAtLeast(1)).toString()),false)
        add(station,2);add(preview,4)
        val row=LinearLayout(this).apply { gravity=Gravity.CENTER_VERTICAL }
        row.addView(label("连续采集站数",15,ink,true),LinearLayout.LayoutParams(0,-2,1f))
        count=EditText(this).apply { inputType=InputType.TYPE_CLASS_NUMBER;setText(state?.getString("count") ?: "1");gravity=Gravity.END;setTextColor(ink);textSize=18f }
        row.addView(count,LinearLayout.LayoutParams(dp(100),-2));add(row,12)
        start=button("开始本地采集") { if (!CollectorService.running.get()) confirm() }
        add(start,18)
        if (catalog.isEmpty()) listOf(station,preview,row,start).forEach { it.visibility=View.GONE }
        add(label("操作地图时请保持腾讯地图在前台。仅在识别电桩和电价图表时临时读取画面，不保存或上传图片。",13),10)
        rule();add(label("最近一次 · 本机存档",16,ink,true),20)
        export=button("导出本次结果") {
            exportFolder=prefs().getString("last",null)
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE);type="application/zip";putExtra(Intent.EXTRA_TITLE,"腾讯站点-$exportFolder.zip")
            },42)
        };add(export,16)
        add(label("本地采集不上传数据。两个模式均不会启动高德或百度任务。",13),12)
    }
    private fun launchTasks(high: Boolean=false) {
        val tappedAt=android.os.SystemClock.elapsedRealtime()
        withScreenAccess { it.startTasks(this,high,tappedAt) }
    }
    private fun withScreenAccess(startRun: (CollectorService) -> Unit) {
        if (CollectorService.running.get() || afterConsent!=null) return
        val service=CollectorService.current ?: return toast("请先开启腾讯站点采集无障碍服务")
        val action: () -> Unit = {
            if (!isFinishing && !isDestroyed && CollectorService.current===service) {
                try { startRun(service);updateControls() } catch (e:Exception) { toast(e.message ?: "启动失败") }
            }
        }
        if (Build.VERSION.SDK_INT>=30) return action()
        try {
            afterConsent=action
            startActivityForResult(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent(),43)
        } catch (_:Exception) { afterConsent=null;toast("无法申请屏幕共享，未开始采集") }
    }
    private fun configure(startAfter: Boolean,high: Boolean=false) {
        val oldRoot=prefs().getString("apiRoot","").orEmpty()
        val body=LinearLayout(this).apply { orientation=LinearLayout.VERTICAL;setPadding(dp(22),dp(12),dp(22),0) }
        val address=EditText(this).apply {
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI;setSingleLine()
            hint="https://服务域名/collector";setText(oldRoot);isSaveEnabled=false
        }
        val secret=EditText(this).apply {
            inputType=InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD;setSingleLine()
            hint=if (oldRoot.isBlank()) "腾讯补采专用令牌" else "留空沿用原令牌";isSaveEnabled=false
            importantForAutofill=View.IMPORTANT_FOR_AUTOFILL_NO
        }
        body.addView(label("请输入同事提供的 HTTPS 服务根地址和补采令牌，不是腾讯地图 Key。",14))
        body.addView(address);body.addView(secret)
        val dialog=AlertDialog.Builder(this).setTitle("任务服务设置").setView(body).setNegativeButton("取消",null)
            .setPositiveButton(if(startAfter) "保存并开始" else "保存",null).show()
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val root=address.text.toString().trim().trimEnd('/')
            val token=secret.text.toString().trim().ifBlank { if(root==oldRoot) prefs().getString("apiToken",null).orEmpty() else "" }
            when {
                !TaskClient.validRoot(root) -> address.error="请输入 HTTPS 根地址，不含查询参数"
                root!=oldRoot && (prefs().contains("pending") || prefs().contains("highPending")) -> address.error="请先用原地址回传暂存结果"
                !token.matches(Regex("[!-~]{32,512}")) -> secret.error="请填写至少 32 位的专用令牌"
                else -> {
                    prefs().edit().putString("apiRoot",root).putString("apiToken",token).apply()
                    dialog.dismiss();if(startAfter) launchTasks(high) else toast("任务服务已保存")
                }
            }
        }
    }
    private fun confirm() {
        if (CollectorService.current==null) return toast("请先在无障碍设置中开启腾讯站点采集")
        val i=index() ?: return toast("请先点选站点或输入有效序号")
        val n=count.text.toString().toIntOrNull() ?: 0
        if (n !in 1..(catalog.size-i+1)) return toast("站数应为 1 至 ${catalog.size-i+1}")
        AlertDialog.Builder(this).setTitle("采集第 $i 至 ${i+n-1} 站？")
            .setMessage("${describe(i)}\n\n即将在腾讯地图中搜索站点、点击和滑动。仅在本机识别，不保存图片。切回本应用可停止采集。")
            .setNegativeButton("取消",null).setPositiveButton("打开腾讯地图") { _,_->
                withScreenAccess { it.startBatch(this,i,n) }
            }.show()
    }
    private fun updateControls() {
        val busy=CollectorService.running.get()
        val stopping=busy && CollectorService.stopped
        connect.text=if (CollectorService.current!=null) "无障碍已连接  ·  管理权限" else "开启腾讯站点采集无障碍服务"
        connect.isEnabled=!busy;settings.isEnabled=!busy;tasks.isEnabled=!busy;highFrequency.isEnabled=!busy
        stop.isEnabled=busy && !stopping
        stop.text=if (stopping) "正在停止…" else "停止采集"
        settings.text=if (prefs().contains("apiToken")) "任务服务已配置  ·  修改" else "任务服务设置"
        val local=!busy && catalog.isNotEmpty()
        station.isEnabled=local;count.isEnabled=local;start.isEnabled=local
        start.setTextColor(blue)
        progress.text=when {
            stopping -> "正在停止，等待当前操作结束…"
            busy -> CollectorService.progress
            else -> prefs().getString("summary","尚未运行")
        }
        export.isEnabled=!busy && !exporting && prefs().contains("last")
        for (control in listOf(connect,tasks,highFrequency,stop,settings,start,export)) control.alpha=if (control.isEnabled) 1f else .45f
    }
    private val refresh=object:Runnable {
        override fun run() { updateControls();main.postDelayed(this,500) }
    }
    override fun onResume() {
        super.onResume()
        visible=WeakReference(this)
        refresh.run()
        if (CollectorService.running.get()) (content.parent as ScrollView).scrollTo(0,0)
    }
    override fun onPause() {
        if (resumed===this) visible=WeakReference(null)
        main.removeCallbacks(refresh);super.onPause()
    }
    override fun onSaveInstanceState(out:Bundle) {
        super.onSaveInstanceState(out);out.putString("station",station.text.toString());out.putString("count",count.text.toString());out.putString("export",exportFolder)
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
        if (requestCode==43 && Build.VERSION.SDK_INT==29) {
            val action=afterConsent ?: return
            afterConsent=null
            if (resultCode!=RESULT_OK || data==null) return toast("未授权屏幕共享，未开始采集")
            try { Android10Capture.open(this,data,action) }
            catch (_:Exception) { toast("无法启动屏幕共享，未开始采集") }
            return
        }
        if (requestCode!=42 || resultCode!=RESULT_OK) return
        val uri=data?.data ?: return
        val dir=File(store(),exportFolder ?: return);exporting=true
        Thread {
            val msg=try {
                ZipOutputStream(checkNotNull(contentResolver.openOutputStream(uri)).buffered()).use { zip ->
                    for (f in dir.walkTopDown().filter { it.isFile && it.name in setOf("result.json","receipt.json") }) {
                        zip.putNextEntry(ZipEntry(f.relativeTo(dir).invariantSeparatorsPath));f.inputStream().use {it.copyTo(zip)};zip.closeEntry()
                    }
                };"采集结果已导出"
            } catch(e:Exception) { "导出失败：${e.message}" }
            main.post { exporting=false;toast(msg) }
        }.start()
    }
}
