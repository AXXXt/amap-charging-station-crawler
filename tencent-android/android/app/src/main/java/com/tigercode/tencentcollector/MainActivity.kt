package com.tigercode.tencentcollector

import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.tabs.TabLayout
import android.app.AlertDialog
import android.content.Intent
import android.graphics.Typeface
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

class MainActivity: AppCompatActivity() {
    companion object {
        @Volatile private var visible=WeakReference<MainActivity>(null)
        internal val resumed get()=visible.get()
    }
    private val main=Handler(Looper.getMainLooper())
    private val catalog by lazy { catalog() }
    private val ink get()=getColor(R.color.console_ink)
    private val muted get()=getColor(R.color.console_muted)
    private lateinit var tabs: TabLayout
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
    private fun add(v:View,margin:Int=12) {
        content.addView(v,LinearLayout.LayoutParams(-1,-2).apply { topMargin=dp(margin) })
    }
    private fun toast(t:String)=Toast.makeText(this,t,Toast.LENGTH_LONG).show()
    private fun index()=station.text.toString().substringBefore("  ").trim().toIntOrNull()?.takeIf { it in 1..catalog.size }
    private fun describe(i:Int):String {
        val row=catalog[i-1]
        return "${row.optString("city")}  ${row.optString("district")}\n${row.getString("station_name")}"
    }
    override fun onCreate(state:Bundle?) {
        super.onCreate(state)
        exportFolder=state?.getString("export")
        setContentView(R.layout.activity_main)
        val root=findViewById<View>(R.id.console)
        if (Build.VERSION.SDK_INT>=30) root.setOnApplyWindowInsetsListener { v,ins ->
            val inset=ins.getInsets(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.displayCutout())
            v.setPadding(inset.left,inset.top,inset.right,inset.bottom);ins
        }
        findViewById<TextView>(R.id.version_text).text="v${packageManager.getPackageInfo(packageName,0).versionName}"
        tabs=findViewById(R.id.console_tabs)
        val pages=listOf(R.id.collect_page,R.id.tools_page,R.id.log_page,R.id.settings_page)
        tabs.addOnTabSelectedListener(object: TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                pages.forEachIndexed { i,id -> findViewById<View>(id).visibility=if(i==tab.position) View.VISIBLE else View.GONE }
            }
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
        tabs.getTabAt(state?.getInt("tab") ?: 0)?.select()
        content=findViewById(R.id.tools)
        connect=findViewById(R.id.connect)
        connect.setOnClickListener { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        findViewById<Button>(R.id.permissions).setOnClickListener { connect.performClick() }
        if (Build.VERSION.SDK_INT==29) findViewById<View>(R.id.consent_note).visibility=View.VISIBLE
        tasks=findViewById(R.id.start_collect_button)
        highFrequency=findViewById(R.id.start_high_frequency_button)
        for ((button,high) in listOf(tasks to false,highFrequency to true)) {
            button.setOnClickListener {
                if (!CollectorService.running.get()) {
                    if (prefs().contains("apiToken")) launchTasks(high) else configure(true,high)
                }
            }
        }
        stop=findViewById(R.id.stop)
        stop.setOnClickListener { if (CollectorService.running.get()) { CollectorService.stop();updateControls() } }
        settings=findViewById(R.id.settings)
        settings.setOnClickListener { configure(false) }
        progress=findViewById(R.id.progress_text)
        add(label(if (catalog.isEmpty()) "未附本地站表，不影响任务补采" else "本地采集 · 起始站点",16,ink,true),0)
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
        start=Button(this).apply { text="开始本地采集" }
        start.setOnClickListener { if (!CollectorService.running.get()) confirm() }
        add(start,18)
        if (catalog.isEmpty()) listOf(station,preview,row,start).forEach { it.visibility=View.GONE }
        add(label("操作地图时请保持腾讯地图在前台。仅在识别电桩和电价图表时临时读取画面，不保存或上传图片。",13),10)
        export=findViewById(R.id.export_results)
        export.setOnClickListener {
            exportFolder=prefs().getString("last",null)
            startActivityForResult(Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE);type="application/zip";putExtra(Intent.EXTRA_TITLE,"腾讯站点-$exportFolder.zip")
            },42)
        }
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
        val connected=CollectorService.current!=null
        findViewById<TextView>(R.id.run_state).text=when { stopping -> "正在停止"; busy -> "采集中"; else -> "未采集" }
        findViewById<TextView>(R.id.accessibility_summary).text=if(connected) "已连接" else "未连接"
        findViewById<TextView>(R.id.task_summary).text=if(prefs().contains("apiToken")) "已配置" else "待配置"
        connect.visibility=if(connected) View.GONE else View.VISIBLE
        stop.visibility=if(busy) View.VISIBLE else View.GONE
        findViewById<View>(R.id.permissions).isEnabled=!busy
        connect.isEnabled=!busy;settings.isEnabled=!busy;tasks.isEnabled=!busy;highFrequency.isEnabled=!busy
        stop.isEnabled=busy && !stopping
        stop.text=if (stopping) "正在停止…" else "停止本机采集"
        settings.text=if (prefs().contains("apiToken")) "任务服务已配置  ·  修改" else "任务服务设置"
        val local=!busy && catalog.isNotEmpty()
        station.isEnabled=local;count.isEnabled=local;start.isEnabled=local
        progress.text=when {
            stopping -> "正在停止，等待当前操作结束…"
            busy -> CollectorService.progress
            else -> prefs().getString("summary","尚未运行")
        }
        findViewById<TextView>(R.id.last_run).text=progress.text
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
        if (CollectorService.running.get()) { tabs.getTabAt(0)?.select();findViewById<ScrollView>(R.id.collect_page).scrollTo(0,0) }
    }
    override fun onPause() {
        if (resumed===this) visible=WeakReference(null)
        main.removeCallbacks(refresh);super.onPause()
    }
    override fun onSaveInstanceState(out:Bundle) {
        super.onSaveInstanceState(out);out.putInt("tab",tabs.selectedTabPosition);out.putString("station",station.text.toString());out.putString("count",count.text.toString());out.putString("export",exportFolder)
    }
    override fun onActivityResult(requestCode:Int,resultCode:Int,data:Intent?) {
        super.onActivityResult(requestCode,resultCode,data)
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
