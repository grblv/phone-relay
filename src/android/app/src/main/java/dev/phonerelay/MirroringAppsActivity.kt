package dev.phonerelay

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.ListView
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Phone-only settings. The inventory, icons and exclusions never go to the receiver. */
class MirroringAppsActivity : ComponentActivity() {
    private lateinit var runtime: MirroringRuntime
    private lateinit var list: ListView
    private lateinit var status: TextView
    private lateinit var selectAll: Button
    private lateinit var deselectAll: Button
    private lateinit var icons: AppIcons
    private lateinit var next: Button

    /** Opened as the setup guide's step: only **Continue** counts as having reviewed the apps. */
    private var setup = false

    /** Every installed app with its current selection, and the ones the search shows. */
    private var apps: List<MirroringAppSelection>? = null
    private var shown = emptyList<MirroringAppSelection>()
    private var query = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_mirroring_apps)
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(R.id.mirroring_apps_screen)) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        findViewById<ImageButton>(R.id.mirroring_apps_info).apply {
            imageTintList = ColorStateList.valueOf(getColor(R.color.relay_faint))
            setOnClickListener {
                StatusDetailsSheet.show(
                    this@MirroringAppsActivity,
                    getString(R.string.mirroring_apps),
                    StatusDetails(getString(R.string.mirroring_apps_guidance)),
                )
            }
        }
        runtime = MirroringRuntime.get(applicationContext)
        icons = AppIcons(applicationContext, lifecycleScope)
        list = findViewById(R.id.mirroring_apps_list)
        status = findViewById(R.id.mirroring_apps_status)
        selectAll = findViewById(R.id.mirroring_apps_select_all)
        deselectAll = findViewById(R.id.mirroring_apps_deselect_all)
        list.setOnItemClickListener { _, _, position, _ ->
            val app = shown[position]
            val selected = list.isItemChecked(position)
            runtime.setAppSelected(app.packageName, selected)
            remember(setOf(app.packageName), selected)
        }
        setup = intent.getBooleanExtra(SETUP, false)
        findViewById<TextView>(R.id.mirroring_apps_step).apply {
            isVisible = setup
            text = SetupStep.APPS.count(context)
        }
        if (setup) findViewById<TextView>(R.id.mirroring_apps_summary).setText(R.string.setup_apps_text)
        next =
            findViewById<Button>(R.id.mirroring_apps_continue).apply {
                isVisible = setup
                setOnClickListener {
                    runtime.mirror.appsReviewed()
                    startActivity(SetupActivity.guide(this@MirroringAppsActivity))
                }
            }
        selectAll.setOnClickListener { setShown(true) }
        deselectAll.setOnClickListener { setShown(false) }
        findViewById<EditText>(R.id.mirroring_apps_search).doAfterTextChanged {
            query = it?.toString().orEmpty()
            show()
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                runtime.inventoryVersion.collectLatest {
                    apps = null
                    show()
                    status.setText(R.string.mirroring_apps_loading)
                    try {
                        apps = withContext(Dispatchers.IO) { runtime.mirror.appSelection() }
                        show()
                        if (setup) next.isEnabled = true else runtime.mirror.appsReviewed()
                    } catch (exception: Exception) {
                        if (exception is CancellationException) throw exception
                        // Inventory errors must not be mistaken for an empty or launcher-only list.
                        status.setText(R.string.mirroring_apps_failed)
                    }
                }
            }
        }
    }

    /** Selects or deselects every app the search shows, in one saved change. */
    private fun setShown(selected: Boolean) {
        val packages = shown.map { it.packageName }.toSet()
        runtime.setAppsSelected(packages, selected)
        remember(packages, selected)
    }

    private fun remember(
        packages: Set<String>,
        selected: Boolean,
    ) {
        apps = apps?.map { if (it.packageName in packages) it.copy(selected = selected) else it }
        shown = shown.map { if (it.packageName in packages) it.copy(selected = selected) else it }
        shown.forEachIndexed { index, app -> list.setItemChecked(index, app.selected) }
    }

    private fun show() {
        val all = apps
        val searching = query.isNotBlank()
        shown = all?.let { matchingApps(it, query) }.orEmpty()
        list.adapter = AppSelectionAdapter(this, shown.map { AppRow(it.appName, it.packageName) }, icons)
        list.clearChoices()
        shown.forEachIndexed { index, app -> list.setItemChecked(index, app.selected) }
        list.isEnabled = all != null
        // An empty list would show its panel as a bare outline.
        list.visibility = if (shown.isEmpty()) View.GONE else View.VISIBLE
        selectAll.isEnabled = shown.isNotEmpty()
        deselectAll.isEnabled = shown.isNotEmpty()
        selectAll.setText(if (searching) R.string.mirroring_apps_select_matches else R.string.mirroring_apps_select_all)
        deselectAll.setText(if (searching) R.string.mirroring_apps_deselect_matches else R.string.mirroring_apps_deselect_all)
        if (all == null) return
        status.text =
            when {
                !searching -> resources.getQuantityString(R.plurals.mirroring_apps_count, all.size, all.size)
                shown.isEmpty() -> getString(R.string.mirroring_apps_no_matches)
                else -> resources.getQuantityString(R.plurals.mirroring_apps_matches, shown.size, shown.size)
            }
    }

    companion object {
        const val SETUP = "setup"
    }
}

/** An app in the list; its text form is the name and package, one per line. */
private class AppRow(val appName: String, val packageName: String) {
    override fun toString() = "$appName\n$packageName"
}

/** Each app as a row with its icon, name, package and a switch showing the list's checked state. */
private class AppSelectionAdapter(
    context: Context,
    rows: List<AppRow>,
    private val icons: AppIcons,
) : ArrayAdapter<AppRow>(context, R.layout.item_app_selection, rows) {
    override fun getView(
        position: Int,
        convertView: View?,
        parent: ViewGroup,
    ): View {
        val view = convertView ?: LayoutInflater.from(context).inflate(R.layout.item_app_selection, parent, false)
        val row = getItem(position)!!
        icons.bind(view.findViewById(R.id.app_icon), row.packageName)
        view.findViewById<TextView>(R.id.setting_title).text = row.appName
        view.findViewById<TextView>(R.id.setting_subtitle).text = row.packageName
        (parent as? ListView)?.let { view.findViewById<CompoundButton>(R.id.setting_switch).isChecked = it.isItemChecked(position) }
        return view
    }
}

/** Loads launcher icons off the main thread and keeps them for this screen. An app without one shows none. */
private class AppIcons(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    private val loaded = mutableMapOf<String, Drawable?>()
    private val loading = mutableSetOf<String>()

    fun bind(
        view: ImageView,
        packageName: String,
    ) {
        view.tag = packageName
        view.setImageDrawable(loaded[packageName]?.let(::copy))
        if (packageName in loaded || !loading.add(packageName)) return
        scope.launch {
            val icon = withContext(Dispatchers.IO) { runCatching { context.packageManager.getApplicationIcon(packageName) }.getOrNull() }
            loading -= packageName
            loaded[packageName] = icon
            if (view.tag == packageName) view.setImageDrawable(icon?.let(::copy))
        }
    }

    /** Rows never share one drawable, because a drawable keeps its own bounds. */
    private fun copy(icon: Drawable): Drawable = icon.constantState?.newDrawable(context.resources) ?: icon
}
