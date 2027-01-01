package cn.silverdragon.draarl.poc.ui

import android.app.Activity
import android.app.AlertDialog
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import cn.silverdragon.draarl.poc.R
import cn.silverdragon.draarl.poc.net.DeviceSelfGroup
import cn.silverdragon.draarl.poc.service.DraarlRadioService

class ChannelsActivity : Activity() {
    private lateinit var tvHeader: TextView
    private lateinit var tvCurrentChannel: TextView
    private lateinit var tvEmpty: TextView
    private lateinit var lvChannels: ListView
    private lateinit var btnRefresh: Button
    private lateinit var btnMembers: Button
    private lateinit var btnBack: Button

    private var radioService: DraarlRadioService? = null
    private var serviceBound = false
    private var currentGroupId = 0
    private var disableSelfSwitch = false
    private var items: List<DeviceSelfGroup> = emptyList()
    private var bodyTextPx = 12f

    private val adapter = object : BaseAdapter() {
        override fun getCount(): Int = items.size
        override fun getItem(position: Int): DeviceSelfGroup = items[position]
        override fun getItemId(position: Int): Long = items[position].id.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val row = (convertView as? LinearLayout) ?: LinearLayout(this@ChannelsActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(10, 8, 10, 8)
                addView(
                    TextView(this@ChannelsActivity).apply {
                        id = android.R.id.text1
                        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                        maxLines = 1
                    }
                )
                addView(
                    TextView(this@ChannelsActivity).apply {
                        id = android.R.id.text2
                        maxLines = 1
                    }
                )
            }
            val group = items[position]
            val active = group.id == currentGroupId
            val tag = if (group.isPrivate) "[私]" else "[公]"
            row.setBackgroundColor(if (active) 0xFF1F3B2D.toInt() else 0x00000000)
            row.findViewById<TextView>(android.R.id.text1).apply {
                text = "$tag ${group.name.ifBlank { "#${group.id}" }}"
                setTextColor(if (active) 0xFF22C55E.toInt() else 0xFFF0F6FC.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
            }
            row.findViewById<TextView>(android.R.id.text2).apply {
                text = "${group.onlineCount}人"
                setTextColor(if (active) 0xFF22C55E.toInt() else 0xFF9FB0C4.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx * 0.9f)
            }
            return row
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            val local = (service as? DraarlRadioService.LocalBinder)?.getService()
            radioService = local
            if (local != null) {
                val st = local.currentState()
                currentGroupId = st.currentGroupId
                disableSelfSwitch = st.disableSelfSwitch
                val cached = local.getCachedChannels()
                if (cached != null && cached.items.isNotEmpty()) {
                    applyGroupsPage(cached)
                } else {
                    renderCurrentHeader(st.displayChannel())
                }
                refreshGroups()
            }
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            radioService = null
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_channels)
        tvHeader = findViewById(R.id.tvChannelsHeader)
        tvCurrentChannel = findViewById(R.id.tvCurrentChannel)
        tvEmpty = findViewById(R.id.tvChannelsEmpty)
        lvChannels = findViewById(R.id.lvChannels)
        btnRefresh = findViewById(R.id.btnChannelsRefresh)
        btnMembers = findViewById(R.id.btnChannelsMembers)
        btnBack = findViewById(R.id.btnChannelsBack)

        val dm = resources.displayMetrics
        val p = DisplayProfile.fromPixels(dm.widthPixels, dm.heightPixels, dm.density)
        bodyTextPx = p.bodyTextPx
        tvHeader.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.statusTextPx)
        tvCurrentChannel.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        tvEmpty.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        for (b in listOf(btnRefresh, btnMembers, btnBack)) {
            b.setTextSize(TypedValue.COMPLEX_UNIT_PX, p.bodyTextPx)
        }

        lvChannels.adapter = adapter
        lvChannels.setOnItemClickListener { _, _, position, _ ->
            val target = items.getOrNull(position) ?: return@setOnItemClickListener
            if (target.id == currentGroupId) {
                finish()
                return@setOnItemClickListener
            }
            if (disableSelfSwitch) {
                Toast.makeText(this, "平台已禁止本机主动切组", Toast.LENGTH_SHORT).show()
                return@setOnItemClickListener
            }
            switchTo(target)
        }
        btnRefresh.setOnClickListener { refreshGroups() }
        btnMembers.setOnClickListener { showMembers() }
        btnBack.setOnClickListener { finish() }

        serviceBound = bindService(
            Intent(this, DraarlRadioService::class.java),
            connection,
            Context.BIND_AUTO_CREATE
        )
    }

    override fun onDestroy() {
        if (serviceBound) {
            runCatching { unbindService(connection) }
            serviceBound = false
        }
        super.onDestroy()
    }

    private fun refreshGroups() {
        val svc = radioService ?: run {
            if (items.isEmpty()) {
                tvEmpty.text = "服务未连接"
                tvEmpty.visibility = View.VISIBLE
            }
            return
        }
        val hasCache = items.isNotEmpty()
        btnRefresh.isEnabled = false
        btnRefresh.text = "刷新中..."
        if (!hasCache) {
            tvEmpty.text = "正在加载频道..."
            tvEmpty.visibility = View.VISIBLE
        }
        svc.loadChannels { result ->
            btnRefresh.isEnabled = true
            btnRefresh.text = "刷新"
            result.onSuccess { page ->
                applyGroupsPage(page)
            }.onFailure { err ->
                if (items.isEmpty()) {
                    tvEmpty.text = err.message ?: "加载失败"
                    tvEmpty.visibility = View.VISIBLE
                } else {
                    Toast.makeText(this, err.message ?: "刷新失败，已显示缓存", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun applyGroupsPage(page: cn.silverdragon.draarl.poc.net.DeviceSelfGroupsPage) {
        currentGroupId = page.currentGroupId
        disableSelfSwitch = page.disableSelfSwitch
        items = page.items
        adapter.notifyDataSetChanged()
        val activeName = page.items.firstOrNull { it.id == page.currentGroupId }?.name.orEmpty()
        val label = if (page.currentGroupId > 0) {
            "#${page.currentGroupId} $activeName".trim()
        } else {
            "未分组"
        }
        renderCurrentHeader(label)
        if (page.items.isEmpty()) {
            tvEmpty.text = "暂无可切换频道\n私有群组请在手机端加入"
            tvEmpty.visibility = View.VISIBLE
        } else {
            tvEmpty.visibility = View.GONE
            lvChannels.requestFocus()
        }
    }

    private fun renderCurrentHeader(channelLabel: String) {
        val lockSuffix = if (disableSelfSwitch) "（已禁止本机切组）" else ""
        tvCurrentChannel.text = "当前: $channelLabel$lockSuffix"
    }

    private fun switchTo(group: DeviceSelfGroup) {
        val svc = radioService ?: return
        svc.switchChannel(group.id, group.name) { result ->
            result.onSuccess { label ->
                currentGroupId = group.id
                tvCurrentChannel.text = "当前: #${group.id} $label"
                adapter.notifyDataSetChanged()
                Toast.makeText(this, "已切到 $label", Toast.LENGTH_SHORT).show()
                finish()
            }.onFailure { err ->
                Toast.makeText(this, err.message ?: "切组失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showMembers() {
        val svc = radioService ?: return
        svc.loadChannelMembers { result ->
            result.onSuccess { members ->
                val text = if (members.isEmpty()) {
                    "当前频道暂无在线台站"
                } else {
                    members.joinToString("\n") { m ->
                        val selfTag = if (m.isSelf) " (本机)" else ""
                        val idText = if (m.callsign.isNotBlank()) "${m.callsign}-${m.ssid}" else m.name
                        "$idText$selfTag"
                    }
                }
                val tv = TextView(this).apply {
                    this.text = text
                    setTextColor(0xFFF0F6FC.toInt())
                    setPadding(16, 16, 16, 16)
                    setTextSize(TypedValue.COMPLEX_UNIT_PX, bodyTextPx)
                }
                val scroll = ScrollView(this).apply { addView(tv) }
                AlertDialog.Builder(this)
                    .setTitle("在线成员 (${members.size})")
                    .setView(scroll)
                    .setPositiveButton("关闭", null)
                    .show()
            }.onFailure { err ->
                Toast.makeText(this, err.message ?: "读取成员失败", Toast.LENGTH_SHORT).show()
            }
        }
    }
}
