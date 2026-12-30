package xyz.linplayer.tvlegacy.ui.local

import android.Manifest
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.StatFs
import android.os.storage.StorageManager
import android.provider.Settings
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import xyz.linplayer.tvlegacy.R
import xyz.linplayer.tvlegacy.data.ToastKind
import xyz.linplayer.tvlegacy.data.obj
import xyz.linplayer.tvlegacy.data.str
import xyz.linplayer.tvlegacy.nav.TvRoute
import xyz.linplayer.tvlegacy.ui.common.BaseTvFragment
import xyz.linplayer.tvlegacy.ui.common.FocusEffects
import java.io.File

class LocalPickerFragment : BaseTvFragment() {

    private data class DirItem(val label: String, val path: String, val meta: String)

    private var tvSub: TextView? = null
    private var tvCount: TextView? = null
    private var tvEmpty: TextView? = null
    private var rvList: RecyclerView? = null
    private var layoutActions: LinearLayout? = null
    private lateinit var adapter: PickerAdapter

    private val dirStack = mutableListOf<String>()
    private var enableScrape: Boolean = true
    private var askedPermission: Boolean = false

    private val requestPermLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) {
                renderCurrentLevel()
            } else {
                showPermissionDenied()
            }
        }

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View = inflater.inflate(R.layout.fragment_list_page, container, false)

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        view.findViewById<TextView>(R.id.tvTitle).text = "选择本机 / U 盘文件夹"
        tvSub = view.findViewById(R.id.tvSub)
        tvCount = view.findViewById(R.id.tvCount)
        tvEmpty = view.findViewById(R.id.tvEmpty)
        layoutActions = view.findViewById(R.id.layoutActions)

        adapter = PickerAdapter { item ->
            dirStack.add(item.path)
            renderCurrentLevel()
        }
        rvList = view.findViewById<RecyclerView>(R.id.rvList).apply {
            layoutManager = LinearLayoutManager(requireContext())
            itemAnimator = null
            adapter = this@LocalPickerFragment.adapter
        }

        checkAndLoad()
    }

    override fun onResume() {
        super.onResume()
        if (hasStoragePermission()) {
            renderCurrentLevel()
        }
    }

    override fun onTvBackPressed(): Boolean {
        if (dirStack.isNotEmpty()) {
            dirStack.removeAt(dirStack.lastIndex)
            renderCurrentLevel()
            return true
        }
        return false
    }

    private fun requiredPermission(): String =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            Manifest.permission.READ_MEDIA_VIDEO
        } else {
            Manifest.permission.READ_EXTERNAL_STORAGE
        }

    private fun hasStoragePermission(): Boolean {
        // Android 5.0-5.1 (API 21-22) grants READ_EXTERNAL_STORAGE at install time
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true
        return ContextCompat.checkSelfPermission(requireContext(), requiredPermission()) ==
            PackageManager.PERMISSION_GRANTED
    }

    private fun checkAndLoad() {
        if (hasStoragePermission()) {
            renderCurrentLevel()
        } else if (!askedPermission) {
            askedPermission = true
            requestPermLauncher.launch(requiredPermission())
        } else {
            showPermissionDenied()
        }
    }

    private fun showPermissionDenied() {
        layoutActions?.removeAllViews()
        layoutActions?.addView(makeActionButton("系统设置授权") {
            runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + requireContext().packageName),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        })
        layoutActions?.addView(makeActionButton("输入自定义路径") { openCustomPathDialog() })
        tvSub?.visibility = View.VISIBLE
        tvSub?.text = "需要存储读取权限才能浏览本机与 U 盘目录"
        tvEmpty?.visibility = View.VISIBLE
        tvEmpty?.text = "尚未授予存储权限，请前往系统设置开启或手动输入路径"
        adapter.submit(emptyList())
    }

    private fun renderCurrentLevel() {
        val actions = layoutActions ?: return
        actions.removeAllViews()

        if (dirStack.isEmpty()) {
            val vols = discoverStorageVolumes(requireContext())
            tvCount?.text = "${vols.size} 个存储卷"
            tvSub?.visibility = View.VISIBLE
            tvSub?.text = "选择内部存储或外接 U 盘 / SD 卡，选定后将作为媒体源挂载"
            actions.addView(makeActionButton("自定义路径") { openCustomPathDialog() })
            tvEmpty?.visibility = if (vols.isEmpty()) View.VISIBLE else View.GONE
            tvEmpty?.text = "未检测到存储卷，可点击右上角「自定义路径」手动挂载"
            adapter.submit(vols)
        } else {
            val curDir = dirStack.last()
            tvSub?.visibility = View.VISIBLE
            tvSub?.text = "当前路径：$curDir"
            val btnMount = makeActionButton("挂载此文件夹") { mountDirectory(curDir) }
            val btnScrape = makeActionButton(if (enableScrape) "自动刮削：开" else "自动刮削：关") {
                enableScrape = !enableScrape
                renderCurrentLevel()
            }
            val btnUp = makeActionButton("返回上一层") {
                dirStack.removeAt(dirStack.lastIndex)
                renderCurrentLevel()
            }
            actions.addView(btnMount)
            actions.addView(btnScrape)
            actions.addView(btnUp)

            val subDirs = File(curDir).listFiles()
                ?.filter { it.isDirectory && !it.name.startsWith(".") }
                ?.sortedBy { it.name.lowercase() }
                ?.map { DirItem(it.name, it.absolutePath, "文件夹") }

            tvCount?.text = "${subDirs?.size ?: 0} 个子目录"
            when {
                subDirs == null -> {
                    tvEmpty?.visibility = View.VISIBLE
                    tvEmpty?.text = "无法读取该目录（权限不足或 U 盘已拔出）"
                    adapter.submit(emptyList())
                }
                subDirs.isEmpty() -> {
                    tvEmpty?.visibility = View.VISIBLE
                    tvEmpty?.text = "此目录下无子文件夹，可直接点击上方「挂载此文件夹」"
                    adapter.submit(emptyList())
                }
                else -> {
                    tvEmpty?.visibility = View.GONE
                    adapter.submit(subDirs)
                }
            }
            btnMount.post { btnMount.requestFocus() }
        }
    }

    private fun openCustomPathDialog() {
        val ctx = requireContext()
        val et = EditText(ctx).apply {
            hint = "/storage/emulated/0/Movies"
            setText(dirStack.lastOrNull() ?: "/storage/emulated/0")
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
        }
        AlertDialog.Builder(ctx, R.style.TvDialogTheme)
            .setTitle("输入自定义文件夹路径")
            .setView(et)
            .setPositiveButton("挂载") { _, _ ->
                val path = et.text.toString().trim()
                if (path.isNotBlank()) mountDirectory(path)
            }
            .setNeutralButton("进入浏览") { _, _ ->
                val path = et.text.toString().trim()
                if (path.isNotBlank()) {
                    dirStack.add(path)
                    renderCurrentLevel()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun mountDirectory(dir: String) {
        viewLifecycleOwner.lifecycleScope.launch {
            runCatching {
                appState.call("source.login", jsonObj("kind" to "local", "base_url" to dir))
            }.onSuccess { res ->
                val sid = res.obj().str("server_id") ?: res.obj().str("server") ?: dir
                runCatching {
                    appState.call(
                        "localmedia.setSourceConfig",
                        jsonObj(
                            "server_id" to sid,
                            "enabled" to enableScrape,
                            "default_view" to if (enableScrape) "library" else "folder",
                        ),
                    )
                }
                if (enableScrape) {
                    runCatching { appState.call("localmedia.scan", jsonObj("server_id" to sid)) }
                }
                val name = dir.trimEnd('/', '\\').substringAfterLast('/').ifBlank { dir }
                appState.toast(
                    if (enableScrape) "已挂载「$name」并开始刮削" else "已挂载「$name」",
                    ToastKind.Ok,
                )
                appState.refreshSession()
                host?.nav?.rail(TvRoute.Home)
            }.onFailure { appState.report(it) }
        }
    }

    private fun discoverStorageVolumes(ctx: Context): List<DirItem> {
        val result = LinkedHashMap<String, DirItem>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val sm = ctx.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            sm?.storageVolumes?.forEach { v ->
                val dir = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    v.directory
                } else {
                    runCatching { v.javaClass.getMethod("getPathFile").invoke(v) as? File }.getOrNull()
                }
                if (dir != null && dir.exists()) {
                    val label = if (v.isPrimary) "内部存储" else v.getDescription(ctx)
                    result[dir.absolutePath] = DirItem(label, dir.absolutePath, formatStat(dir))
                }
            }
        }
        // Fallback for Android 5.0–6.0 (API 21–23) and USB mounts under /storage or /mnt/media_rw
        val primary = Environment.getExternalStorageDirectory()
        if (primary != null && primary.exists() && primary.absolutePath !in result) {
            result[primary.absolutePath] = DirItem("内部存储", primary.absolutePath, formatStat(primary))
        }
        listOf("/storage", "/mnt/usb", "/mnt/media_rw").forEach { root ->
            File(root).listFiles()?.forEach { f ->
                if (f.isDirectory && f.canRead() && f.name !in setOf("self", "emulated", "knox-emulated")) {
                    if (f.absolutePath !in result) {
                        result[f.absolutePath] = DirItem("外接存储 (${f.name})", f.absolutePath, formatStat(f))
                    }
                }
            }
        }
        return result.values.toList()
    }

    private fun formatStat(dir: File): String = runCatching {
        val stat = StatFs(dir.path)
        "可用 ${fmtBytes(stat.availableBytes)} / 共 ${fmtBytes(stat.totalBytes)}"
    }.getOrDefault(dir.absolutePath)

    private fun fmtBytes(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        return if (gb >= 1.0) "%.1f GB".format(gb) else "%.0f MB".format(bytes / (1024.0 * 1024.0))
    }

    private fun makeActionButton(label: String, onClick: () -> Unit): Button =
        Button(requireContext(), null, 0, R.style.TvButton).apply {
            text = label
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                resources.getDimensionPixelSize(R.dimen.tv_control_height),
            ).apply { leftMargin = 10 }
            FocusEffects.bind(this)
            setOnClickListener { onClick() }
        }

    private fun jsonObj(vararg pairs: Pair<String, Any>): JsonObject =
        JsonObject(pairs.associate { (k, v) ->
            k to when (v) {
                is JsonElement -> v
                is Number -> JsonPrimitive(v)
                is Boolean -> JsonPrimitive(v)
                else -> JsonPrimitive(v.toString())
            }
        })

    override fun onDestroyView() {
        tvSub = null
        tvCount = null
        tvEmpty = null
        rvList = null
        layoutActions = null
        super.onDestroyView()
    }

    private class PickerAdapter(
        private val onClick: (DirItem) -> Unit,
    ) : RecyclerView.Adapter<PickerAdapter.VH>() {

        private var items: List<DirItem> = emptyList()

        fun submit(list: List<DirItem>) {
            items = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_VERTICAL
                setBackgroundResource(R.drawable.bg_nav_item)
                setPadding(20, 14, 20, 14)
                layoutParams = RecyclerView.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = 8 }
            }
            val tvTitle = TextView(ctx).apply {
                setTextColor(Color.parseColor("#F2F5F8"))
                textSize = 15f
                maxLines = 2
            }
            val tvMeta = TextView(ctx).apply {
                setTextColor(Color.parseColor("#9AA6B8"))
                textSize = 12f
                maxLines = 1
                setPadding(0, 4, 0, 0)
            }
            row.addView(tvTitle)
            row.addView(tvMeta)
            FocusEffects.bind(row, scale = 1.02f)
            return VH(row, tvTitle, tvMeta)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tvTitle.text = "📁  ${item.label}"
            holder.tvMeta.text = item.meta
            holder.itemView.setOnClickListener { onClick(item) }
        }

        override fun getItemCount(): Int = items.size

        class VH(root: View, val tvTitle: TextView, val tvMeta: TextView) : RecyclerView.ViewHolder(root)
    }

    companion object {
        fun newInstance(): LocalPickerFragment = LocalPickerFragment()
    }
}
