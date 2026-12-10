package com.cleanyourmobile

import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.ActivityNotFoundException
import android.content.res.Configuration
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.UserHandle
import android.provider.Settings
import android.util.LruCache
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.MenuItem
import android.view.inputmethod.EditorInfo
import android.widget.ImageView
import android.widget.HorizontalScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.appbar.AppBarLayout
import com.google.android.material.card.MaterialCardView
import com.google.android.material.checkbox.MaterialCheckBox
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import rikka.shizuku.Shizuku
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    companion object {
        private val changingPackages = AtomicBoolean()
    }

    data class Row(
        val id: String,
        val entry: Db.Pkg,
        val priority: Priority,
        val blockedBecause: String?,
        val alreadyOff: Boolean,
        var selected: Boolean = false,
        /** Installed but absent from the database: shown, never offered. */
        val unrated: Boolean = false,
    ) {
        val actionable: Boolean get() = blockedBecause == null && !alreadyOff

        /**
         * Name and id, lowercased once at construction. The search filter used
         * to lowercase both on every keystroke for every row, and listing
         * unrated packages roughly tripled how many rows that is. Declared in
         * the body rather than the constructor so it stays out of equals().
         */
        val searchKey: String = (entry.name + " " + id).lowercase()
    }

    private lateinit var db: Db
    private lateinit var brand: Brand
    private lateinit var backup: Backup

    private lateinit var deviceName: TextView
    private lateinit var deviceSub: TextView
    private lateinit var deviceCard: View
    private lateinit var deviceCounts: TextView
    private lateinit var emptyApps: TextView
    private lateinit var shizukuStatus: TextView
    private lateinit var shizukuAction: MaterialButton
    private lateinit var summary: TextView
    private lateinit var progress: LinearProgressIndicator
    private lateinit var listView: RecyclerView
    private lateinit var filters: ChipGroup
    private lateinit var searchInput: TextInputEditText
    private lateinit var actionBar: MaterialCardView
    private lateinit var runButton: MaterialButton
    private lateinit var header: AppBarLayout
    private var appCounts = ""
    private var allCounts = ""
    private var keyboardVisible = false
    private val compactHeight get() = resources.configuration.screenHeightDp < 480

    private val all = mutableListOf<Row>()
    private val shown = mutableListOf<Row>()
    private val adapter by lazy { Adapter() }
    private val main = Handler(Looper.getMainLooper())

    private var filter = Filter.SUGGESTED
    private var query = ""
    private var sort = AppSort.IMPACT

    private enum class AppSort(val label: String) {
        IMPACT("Impact"), NAME("App name"), PACKAGE("Package name")
    }

    /** Matches scripts/debloat.sh. AGENTS.md: not six, not "just this once". */
    private val batchSize = 5
    private val maxConsecutiveFailures = 3

    private val permissionListener = Shizuku.OnRequestPermissionResultListener { _, _ -> refresh() }
    private val binderReceived = Shizuku.OnBinderReceivedListener { refresh() }
    private val binderDead = Shizuku.OnBinderDeadListener { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        setSupportActionBar(findViewById(R.id.toolbar))
        bindViews()
        configureInsets()
        filter = Filter.values().firstOrNull { it.name == savedInstanceState?.getString("filter") }
            ?: Filter.SUGGESTED
        sort = AppSort.values().firstOrNull { it.name == savedInstanceState?.getString("sort") }
            ?: AppSort.IMPACT
        searchInput.setText(savedInstanceState?.getString("query").orEmpty())

        db = try {
            Db.load(this)
        } catch (t: Throwable) {
            fatal("Cannot start: " + t.message)
            return
        }
        if (Guard.guardUnusable(db)) {
            fatal(
                "Cannot start: the never-touch list looks truncated (" +
                    db.essentials.size + " entries). Refusing to run without a guard."
            )
            return
        }

        backup = Backup(this)
        buildFilterChips()

        Shizuku.addRequestPermissionResultListener(permissionListener)
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)

        val selected = savedInstanceState?.getStringArrayList("selected").orEmpty().toSet()
        scan(selected)
        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (::backup.isInitialized) refresh()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString("filter", filter.name)
        outState.putString("sort", sort.name)
        outState.putString("query", searchInput.text?.toString())
        outState.putStringArrayList("selected", ArrayList(all.filter { it.selected }.map { it.id }))
    }

    private fun configureInsets() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val screen = findViewById<View>(R.id.screen)
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK ==
            Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, screen).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        ViewCompat.setOnApplyWindowInsetsListener(screen) { view, insets ->
            val safe = insets.getInsets(WindowInsetsCompat.Type.systemBars() or
                WindowInsetsCompat.Type.displayCutout())
            val keyboard = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.updatePadding(safe.left, safe.top, safe.right, maxOf(safe.bottom, keyboard.bottom))
            val isTyping = insets.isVisible(WindowInsetsCompat.Type.ime())
            if (keyboardVisible != isTyping) {
                keyboardVisible = isTyping
                deviceCard.isVisible = !compactHeight && !isTyping
                findViewById<View>(R.id.shizukuCard).isVisible = !isTyping
                (filters.parent as View).isVisible = !compactHeight || !isTyping
                (summary.parent as View).isVisible = !compactHeight || !isTyping
                updateActionBar()
            }
            insets
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        Shizuku.removeRequestPermissionResultListener(permissionListener)
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
    }

    private fun bindViews() {
        deviceName = findViewById(R.id.deviceName)
        deviceSub = findViewById(R.id.deviceSub)
        deviceCounts = findViewById(R.id.deviceCounts)
        emptyApps = findViewById(R.id.emptyApps)
        shizukuStatus = findViewById(R.id.shizukuStatus)
        shizukuAction = findViewById(R.id.shizukuAction)
        summary = findViewById(R.id.summary)
        progress = findViewById(R.id.progress)
        listView = findViewById(R.id.list)
        filters = findViewById(R.id.filters)
        searchInput = findViewById(R.id.searchInput)
        actionBar = findViewById(R.id.actionBar)
        runButton = findViewById(R.id.runButton)
        header = findViewById(R.id.header)

        deviceCard = findViewById(R.id.deviceCard)
        deviceCard.setOnClickListener { showDeviceDetails() }
        deviceCard.isVisible = !compactHeight

        listView.layoutManager = LinearLayoutManager(this)
        listView.adapter = adapter
        actionBar.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> updateListPadding() }
        searchInput.setOnEditorActionListener { _, action, _ ->
            if (action != EditorInfo.IME_ACTION_SEARCH) return@setOnEditorActionListener false
            hideKeyboard()
            true
        }
        findViewById<MaterialButton>(R.id.sortApps).setOnClickListener { chooseSort() }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) {
                query = s?.toString()?.trim()?.lowercase() ?: ""
                applyFilter(scrollToTop = true)
            }
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
        })

        findViewById<MaterialButton>(R.id.clearSelection).setOnClickListener {
            all.forEach { it.selected = false }
            applyFilter()
        }
        runButton.setOnClickListener { confirmAndRun() }
    }

    private fun fatal(message: String) {
        shizukuStatus.text = message
        shizukuAction.isEnabled = false
        runButton.isEnabled = false
        deviceName.setText(R.string.app_name)
    }

    private fun buildFilterChips() {
        // The selected chip has to be unmistakable: at default Material tinting
        // on this dark palette, checked and unchecked were nearly identical.
        val accent = androidx.core.content.ContextCompat.getColor(this, R.color.glass_fill)
        val onAccent = androidx.core.content.ContextCompat.getColor(this, R.color.cym_foreground)
        val muted = androidx.core.content.ContextCompat.getColor(this, R.color.cym_muted_foreground)
        val border = androidx.core.content.ContextCompat.getColor(this, R.color.cym_border)
        val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())

        for (f in Filter.values()) {
            val chip = Chip(this).apply {
                id = View.generateViewId()
                text = f.label
                isCheckable = true
                isChecked = f == filter
                chipBackgroundColor = android.content.res.ColorStateList(
                    states, intArrayOf(accent, android.graphics.Color.TRANSPARENT)
                )
                setTextColor(
                    android.content.res.ColorStateList(states, intArrayOf(onAccent, muted))
                )
                chipStrokeWidth = 0f
                shapeAppearanceModel = shapeAppearanceModel.toBuilder()
                    .setAllCornerSizes(resources.displayMetrics.density * 18f).build()
                textSize = 12f
                chipStrokeColor = android.content.res.ColorStateList(
                    states, intArrayOf(accent, border)
                )
                isCheckedIconVisible = false
                setOnClickListener {
                    filter = f
                    applyFilter(scrollToTop = true)
                }
            }
            filters.addView(chip)
        }
        syncFilterChips()
    }

    /**
     * Keep programmatic filter changes visible in the horizontal chip row.
     */
    private fun syncFilterChips() {
        val values = Filter.values()
        for (i in 0 until filters.childCount) {
            val chip = filters.getChildAt(i) as? Chip ?: continue
            if (i < values.size) chip.isChecked = values[i] == filter
        }
        filters.post {
            val selected = filters.getChildAt(filter.ordinal) ?: return@post
            val scroll = filters.parent as HorizontalScrollView
            if (selected.left < scroll.scrollX || selected.right > scroll.scrollX + scroll.width) {
                scroll.smoothScrollTo((selected.left + selected.right - scroll.width) / 2, 0)
            }
        }
    }

    // ----------------------------------------------------------------- scan --

    private fun liveState(): Guard.LiveState {
        val home = packageManager.resolveActivity(
            Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
            PackageManager.MATCH_DEFAULT_ONLY,
        )?.activityInfo?.packageName
        val ime = Settings.Secure.getString(contentResolver, Settings.Secure.DEFAULT_INPUT_METHOD)
            ?.substringBefore('/')
        return Guard.LiveState(home, ime)
    }

    private fun scan(selected: Set<String> = all.filter { it.selected }.map { it.id }.toSet()) {
        val installed = packageManager.getInstalledApplications(0)
        val names = installed.map { it.packageName }
        brand = Brand.detect(this, names)

        val live = liveState()
        all.clear()
        var recognised = 0
        var blocked = 0
        var off = 0
        var unrated = 0
        var regular = 0

        for (app in installed) {
            // Not a system app: no system copy to fall back on, so never offered.
            if (app.flags and ApplicationInfo.FLAG_SYSTEM == 0) {
                regular++
                continue
            }
            val id = app.packageName
            val entry = db.packages[id]
            if (entry == null) {
                // Previously this just `continue`d, so an installed package the
                // database did not know never appeared anywhere in the app. On
                // an oplus phone that is a large slice of what is installed,
                // and it read as the app failing to detect anything. Show it,
                // marked unrated, and never offer it: an unrated package is
                // evidence for a human, not a verdict.
                //
                // Run the guard on it even so. A good share of these are RRO
                // overlays, framework resources and GPU drivers, which the
                // protected-name pattern already refuses. Calling those
                // "unrated" invited the user to report build infrastructure
                // for rating, and left the Unrated list a worse worklist than
                // it should be. Protected is protected; only what the guard
                // would actually allow is genuinely waiting on a rating.
                // These are rows now, so they belong in the "already off"
                // count too. Leaving them out understated it.
                if (!app.enabled) off++
                val unknownReason = Guard.blockReason(id, db, live)
                val syntheticEntry = Db.Pkg(
                    id = id,
                    brand = "",
                    category = "unknown",
                    safety = "Unrated",
                    name = id,
                    description = "",
                    ifRemoved = "",
                )
                if (unknownReason != null) {
                    blocked++
                    all.add(
                        Row(
                            id = id,
                            entry = syntheticEntry,
                            priority = Priority.LOW,
                            blockedBecause = unknownReason,
                            alreadyOff = !app.enabled,
                            unrated = false,
                        )
                    )
                    continue
                }
                unrated++
                all.add(
                    Row(
                        id = id,
                        entry = syntheticEntry,
                        priority = Priority.LOW,
                        blockedBecause = "not in the database",
                        alreadyOff = !app.enabled,
                        unrated = true,
                    )
                )
                continue
            }
            recognised++
            val reason = Guard.blockReason(id, db, live)
            if (reason != null) blocked++
            if (!app.enabled) off++
            all.add(Row(id, entry, Priority.of(entry), reason, !app.enabled,
                selected = app.enabled && reason == null && id in selected))
        }

        val maker = Build.MANUFACTURER.takeUnless { it.equals("unknown", ignoreCase = true) ||
            Build.MODEL.startsWith(it, ignoreCase = true) }
        deviceName.text = listOfNotNull(maker?.replaceFirstChar { it.uppercase() }, Build.MODEL)
            .joinToString(" ")
        deviceSub.text = listOf(brand.displayName, brand.osName, "Android ${Build.VERSION.RELEASE}")
            .filter { it.isNotBlank() && !it.equals("unknown", ignoreCase = true) }
            .distinct()
            .joinToString(" · ")
        deviceCounts.text = all.size.toString()
        findViewById<TextView>(R.id.deviceDisabled).text = "$off disabled"
        appCounts = "${all.size} system apps\n$recognised rated by the database\n" +
            "$blocked protected\n$unrated unrated\n$off disabled"
        allCounts = "$regular regular apps left alone · ${installed.size} installed in total"
        applyFilter()
    }

    private fun applyFilter(scrollToTop: Boolean = false) {
        shown.clear()
        for (row in all) {
            val passesFilter = when (filter) {
                Filter.SUGGESTED -> row.actionable && row.priority != Priority.LOW &&
                    row.entry.safety == "Recommended"
                Filter.HIGH_IMPACT -> row.actionable && row.priority == Priority.HIGH
                Filter.ALL -> true
                Filter.KEPT -> row.blockedBecause != null && !row.unrated
                Filter.UNRATED -> row.unrated
                Filter.DISABLED -> row.alreadyOff
                Filter.SELECTED -> row.selected && row.actionable
            }
            if (!passesFilter) continue
            if (query.isNotEmpty() && !row.searchKey.contains(query)) continue
            shown.add(row)
        }
        val order: Comparator<Row> = when (sort) {
            AppSort.IMPACT -> compareBy<Row>({ it.priority.ordinal }, { it.entry.rank }, { it.entry.name.lowercase() })
            AppSort.NAME -> compareBy { it.entry.name.lowercase() }
            AppSort.PACKAGE -> compareBy { it.id }
        }
        shown.sortWith(order.thenBy { it.id })
        adapter.notifyDataSetChanged()
        if (scrollToTop) listView.scrollToPosition(0)
        summary.text = resources.getQuantityString(R.plurals.apps_shown, shown.size, shown.size)
        emptyApps.text = when {
            query.isNotEmpty() -> "No matches. Try a different search or filter."
            filter == Filter.SELECTED -> "Select apps using the checkboxes beside their names."
            filter == Filter.DISABLED -> "No system apps are currently disabled."
            filter == Filter.SUGGESTED -> "No suggested apps for this device. Browse all system apps to see the rest."
            else -> "No apps match this filter."
        }
        emptyApps.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
        updateActionBar()
    }

    private fun updateActionBar() {
        val count = all.count { it.selected && it.actionable }
        val visible = count > 0 && !keyboardVisible
        if (actionBar.isVisible != visible && actionBar.isLaidOut &&
            android.animation.ValueAnimator.areAnimatorsEnabled()) {
            android.transition.TransitionManager.beginDelayedTransition(
                actionBar.parent as ViewGroup,
                android.transition.TransitionSet()
                    .addTransition(android.transition.Fade())
                    .addTransition(android.transition.Slide(android.view.Gravity.BOTTOM)
                        .addTarget(actionBar))
                    .setDuration(240)
            )
        }
        actionBar.isVisible = visible
        runButton.text = getString(R.string.review_selection, count)
        runButton.isEnabled = !changingPackages.get()
        updateListPadding()
    }

    private fun updateListPadding() {
        val extra = if (actionBar.visibility == View.VISIBLE) actionBar.height else 0
        val bottom = (12 * resources.displayMetrics.density).toInt() + extra
        if (listView.paddingBottom != bottom) listView.updatePadding(bottom = bottom)
    }

    private fun chooseSort() {
        val choices = AppSort.values()
        MaterialAlertDialogBuilder(this)
            .setTitle("Sort apps by")
            .setSingleChoiceItems(choices.map { it.label }.toTypedArray(), sort.ordinal) { dialog, index ->
                sort = choices[index]
                applyFilter(scrollToTop = true)
                dialog.dismiss()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showDeviceDetails() {
        if (!::brand.isInitialized) return
        MaterialAlertDialogBuilder(this)
            .setTitle(deviceName.text)
            .setMessage(listOf(deviceSub.text, appCounts, allCounts, brand.notes)
                .filter { it.isNotBlank() }.joinToString("\n\n"))
            .setPositiveButton("Close", null)
            .show()
    }

    private fun hideKeyboard() {
        WindowCompat.getInsetsController(window, searchInput).hide(WindowInsetsCompat.Type.ime())
        searchInput.clearFocus()
    }

    private fun focusSearch() {
        header.setExpanded(true, false)
        searchInput.requestFocus()
        searchInput.post {
            WindowCompat.getInsetsController(window, searchInput).show(WindowInsetsCompat.Type.ime())
        }
    }

    // ---------------------------------------------------------------- state --

    private fun shizukuManagerInstalled(): Boolean = try {
        packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
    }

    private fun refresh() {
        ShizukuOps.setManagerInstalled(shizukuManagerInstalled())
        when (ShizukuOps.state()) {
            ShizukuOps.State.NOT_INSTALLED -> showShizuku(
                "Shizuku is needed to change apps.",
                "Set up"
            ) { showShizukuSetup() }

            ShizukuOps.State.NOT_RUNNING -> showShizuku(
                "Shizuku is stopped.",
                "Open Shizuku"
            ) {
                packageManager.getLaunchIntentForPackage("moe.shizuku.privileged.api")
                    ?.let { startActivity(it) } ?: refresh()
            }

            ShizukuOps.State.NEEDS_PERMISSION -> showShizuku(
                "Shizuku permission required.",
                "Grant access"
            ) { ShizukuOps.requestPermission() }

            ShizukuOps.State.READY -> {
                shizukuStatus.text = "Shizuku connected"
                shizukuAction.visibility = View.GONE
            }
        }
    }

    private fun showShizuku(text: String, button: String, action: () -> Unit) {
        shizukuStatus.text = text
        shizukuAction.visibility = View.VISIBLE
        shizukuAction.text = button
        shizukuAction.setOnClickListener { action() }
    }

    private fun showShizukuSetup() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Set up Shizuku")
            .setMessage("Install Shizuku, then start it with Wireless debugging on Android 11 or later, " +
                "or use ADB from a computer. After a reboot, start Shizuku again.")
            .setNegativeButton("Close", null)
            .setPositiveButton("Get Shizuku") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/RikkaApps/Shizuku/releases")))
                } catch (_: ActivityNotFoundException) {
                    Toast.makeText(this, "Open github.com/RikkaApps/Shizuku on another device.", Toast.LENGTH_LONG).show()
                }
            }
            .show()
    }

    // ------------------------------------------------------------- the run --

    private fun confirmAndRun() {
        val chosen = all.filter { it.selected && it.actionable }
        if (chosen.isEmpty()) return
        hideKeyboard()
        val ready = ShizukuOps.state() == ShizukuOps.State.READY

        val preview = chosen.groupBy { it.entry.category }.entries.joinToString("\n\n") { (category, rows) ->
            category.replace('_', ' ').replaceFirstChar { it.uppercase() } + "\n" +
                rows.joinToString("\n\n") {
                    "${it.entry.name} (${it.id})\n${it.entry.description}\n" +
                        "If disabled: ${it.entry.ifRemoved}\nDatabase rating: ${it.entry.safety}"
                }
        }
        val review = MaterialAlertDialogBuilder(this)
            .setTitle("Review " + chosen.size + " app" + (if (chosen.size == 1) "" else "s"))
            .setMessage(
                "Disabling keeps app data. A snapshot is saved before the first change.\n\n" +
                    preview
            )
            .setNegativeButton("Cancel", null)
            .setNeutralButton("Edit selection") { _, _ ->
                searchInput.setText("")
                filter = Filter.SELECTED
                syncFilterChips()
                header.setExpanded(true)
                applyFilter(scrollToTop = true)
            }
        if (ready) {
            review.setPositiveButton("Disable") { _, _ -> run(chosen) }
        } else {
            review.setPositiveButton("Set up") { _, _ -> showShizukuSetup() }
        }
        review.show()
    }

    private fun run(chosen: List<Row>) {
        if (!beginPackageChange()) return
        runButton.isEnabled = false
        progress.visibility = View.VISIBLE
        progress.max = chosen.size
        progress.progress = 0

        thread {
            var done = 0
            var attempted = 0
            var consecutive = 0
            val problems = mutableListOf<String>()

            try {
                check(!Guard.guardUnusable(db)) { "The essential package list is unavailable." }
                check(hasHome()) { "No launcher answers HOME. The run did not start." }
                backup.captureSnapshot(brand)
                backup.startSession()
                for (batch in chosen.chunked(batchSize)) {
                    val attemptedChanges = mutableListOf<Row>()
                    var verifiedInBatch = 0
                    try {
                        for (row in batch) {
                            val app = try {
                                packageManager.getApplicationInfo(row.id, 0)
                            } catch (_: PackageManager.NameNotFoundException) {
                                null
                            }
                            val reason = Guard.blockReason(row.id, db, liveState()) ?: when {
                                app == null -> "package is no longer installed"
                                app.flags and ApplicationInfo.FLAG_SYSTEM == 0 -> "package is not a system app"
                                !app.enabled -> "package is already disabled"
                                else -> null
                            }
                            if (reason != null) {
                                problems.add("${row.entry.name}: refused, $reason")
                            } else {
                                backup.recordDisabled(row.id)
                                attemptedChanges.add(row)
                                val reply = ShizukuOps.disable(row.id)
                                if (reply.ok && ShizukuOps.isDisabled(row.id)) {
                                    verifiedInBatch++
                                    consecutive = 0
                                } else {
                                    consecutive++
                                    val message = if (reply.ok) "disable could not be verified"
                                        else ShizukuOps.explainFailure(reply.output)
                                    problems.add("${row.entry.name}: $message")
                                }
                            }
                            val processed = ++attempted
                            main.post { progress.progress = processed }
                            if (consecutive >= maxConsecutiveFailures) {
                                problems.add("Stopped after $consecutive consecutive failures.")
                                break
                            }
                        }
                    } finally {
                        if (!ShizukuOps.healthCheck() || !hasHome()) {
                            val failedRestores = attemptedChanges.asReversed().filterNot { row ->
                                val restored = ShizukuOps.enable(row.id).ok
                                if (restored) backup.resolveRecord(row.id)
                                restored
                            }
                            val detail = if (failedRestores.isEmpty()) "Rollback commands completed."
                                else "Could not confirm rollback for: " +
                                    failedRestores.joinToString { it.entry.name } + "."
                            error("The phone failed its health check. $detail " +
                                "If it is unresponsive, reboot first, then reconnect Shizuku and open Restore apps.")
                        }
                    }
                    done += verifiedInBatch
                    if (consecutive >= maxConsecutiveFailures) break
                }
            } catch (e: Exception) {
                problems.add(e.message ?: "The run stopped unexpectedly.")
            }

            main.post {
                changingPackages.set(false)
                if (isDestroyed || isFinishing) return@post
                progress.visibility = View.GONE
                refresh()
                all.forEach { it.selected = false }
                if (filter == Filter.SELECTED) {
                    filter = if (done > 0) Filter.DISABLED else Filter.SUGGESTED
                    syncFilterChips()
                }
                scan()
                val detail = if (problems.isEmpty()) "" else "\n\n" + problems.joinToString("\n")
                MaterialAlertDialogBuilder(this)
                    .setTitle(if (problems.isEmpty()) "Done" else "Finished with problems")
                    .setMessage("Verified disabled in completed batches: $done\n" +
                        "Not reached: ${chosen.size - attempted}" + detail)
                    .setPositiveButton("OK", null)
                    .show()
            }
        }
    }

    private fun hasHome(): Boolean = packageManager.queryIntentActivities(
        Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME),
        PackageManager.MATCH_DEFAULT_ONLY,
    ).isNotEmpty()

    private fun beginPackageChange(): Boolean {
        val message = when {
            Process.myUserHandle() != UserHandle.getUserHandleForUid(0) ->
                "Package changes are available from the primary Android user."
            ShizukuOps.state() != ShizukuOps.State.READY -> "Connect Shizuku first."
            Shizuku.getUid() != 2000 -> "Start Shizuku with Wireless debugging or ADB."
            !changingPackages.compareAndSet(false, true) -> "A package change is already running."
            else -> return true
        }
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        return false
    }

    // --------------------------------------------------------------- menu ----

    override fun onCreateOptionsMenu(menu: android.view.Menu): Boolean {
        menu.add(0, 6, 0, "Search").setIcon(R.drawable.ic_search)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 1, 1, "Restore apps").setIcon(R.drawable.ic_restore)
            .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        menu.add(0, 7, 2, "Device details")
        menu.add(0, 8, 3, "Refresh apps")
        menu.add(0, 2, 4, "Export backup")
        menu.add(0, 4, 5, "Import preset")
        menu.add(0, 3, 6, "Export preset")
        menu.add(0, 5, 7, "Appearance")
        return true
    }

    override fun onOptionsItemSelected(item: android.view.MenuItem): Boolean {
        if (item.itemId == 6) {
            focusSearch()
            return true
        }
        if (!::backup.isInitialized) return false
        if (changingPackages.get()) {
            Toast.makeText(this, "Wait for the current package change to finish.", Toast.LENGTH_SHORT).show()
            return true
        }
        when (item.itemId) {
            1 -> chooseAppsToRestore()
            2 -> exportBackup()
            3 -> exportPreset()
            4 -> chooseImportSource()
            5 -> chooseTheme()
            7 -> showDeviceDetails()
            8 -> {
                scan()
                refresh()
            }
            else -> return super.onOptionsItemSelected(item)
        }
        return true
    }

    private fun chooseAppsToRestore() {
        if (changingPackages.get()) return
        val packages = backup.stillOff()
        if (packages.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("Restore apps")
                .setMessage("Apps you disable here will be available to restore here.")
                .setPositiveButton("Close", null)
                .show()
            return
        }
        val selected = BooleanArray(packages.size) { true }
        val labels = packages.map { pkg ->
            db.packages[pkg]?.name?.let { "$it\n$pkg" } ?: pkg
        }.toTypedArray()
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle("Restore apps")
            .setMultiChoiceItems(labels, selected) { di, index, checked ->
                selected[index] = checked
                (di as AlertDialog).getButton(AlertDialog.BUTTON_POSITIVE)
                    .isEnabled = selected.any { it }
            }
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Continue") { _, _ ->
                confirmRestore(packages.filterIndexed { index, _ -> selected[index] })
            }
            .create()
        dialog.show()
    }

    private fun confirmRestore(packages: List<String>) {
        if (packages.isEmpty() || changingPackages.get()) return
        MaterialAlertDialogBuilder(this)
            .setTitle(if (packages.size == 1) "Restore app?" else "Restore ${packages.size} apps?")
            .setMessage(packages.joinToString("\n") { db.packages[it]?.name ?: it })
            .setNegativeButton("Cancel", null)
            .setPositiveButton("Restore") { _, _ ->
                if (!beginPackageChange()) return@setPositiveButton
                thread {
                    val problems = mutableListOf<String>()
                    var restored = 0
                    try {
                        val pending = backup.stillOff().toSet()
                        for (pkg in packages.filter { it in pending }) {
                            val command = backup.restoreCommand(pkg) ?: continue
                            val reply = if (command.startsWith("pm enable ")) ShizukuOps.enable(pkg)
                                else ShizukuOps.installExisting(pkg)
                            if (reply.ok) {
                                restored++
                                backup.resolveRecord(pkg)
                            } else {
                                problems.add("$pkg: " + ShizukuOps.explainFailure(reply.output))
                            }
                        }
                    } catch (e: Exception) {
                        problems.add(e.message ?: "Restore stopped unexpectedly.")
                    }
                    main.post {
                        changingPackages.set(false)
                        if (isDestroyed || isFinishing) return@post
                        refresh()
                        scan()
                        MaterialAlertDialogBuilder(this)
                            .setTitle("Restore results")
                            .setMessage((listOf("Restored $restored of ${packages.size} app(s).") + problems)
                                .joinToString("\n"))
                            .setPositiveButton("OK", null)
                            .show()
                    }
                }
            }
            .show()
    }

    private fun showPackageDetails(row: Row) {
        val entry = row.entry
        val details = listOfNotNull(
            row.id.takeUnless { it == entry.name },
            entry.description.takeIf { it.isNotBlank() },
            entry.ifRemoved.takeIf { it.isNotBlank() }?.let { "If disabled\n$it" },
            if (entry.safety == "Unrated") null else "Database rating · ${entry.safety}",
            when {
                row.unrated -> "This package has no database rating."
                row.blockedBecause != null -> "Protected · ${row.blockedBecause}"
                else -> null
            },
            if (row.alreadyOff) "Currently disabled" else null,
        ).joinToString("\n\n")
        val dialog = MaterialAlertDialogBuilder(this)
            .setTitle(entry.name)
            .setMessage(details)
            .setNegativeButton("Close", null)
            .setNeutralButton("Copy package ID") { _, _ ->
                getSystemService(ClipboardManager::class.java)
                    .setPrimaryClip(android.content.ClipData.newPlainText("Package ID", row.id))
                if (Build.VERSION.SDK_INT < 33) {
                    Toast.makeText(this, "Package ID copied", Toast.LENGTH_SHORT).show()
                }
            }
        if (row.alreadyOff && !changingPackages.get() && backup.restoreCommand(row.id) != null) {
            dialog.setPositiveButton("Restore") { _, _ -> confirmRestore(listOf(row.id)) }
        }
        dialog.show()
    }

    private fun chooseTheme() {
        val modes = ThemeMode.values()
        val current = ThemeMode.load(this)
        MaterialAlertDialogBuilder(this)
            .setTitle("Appearance")
            .setSingleChoiceItems(
                modes.map { it.label }.toTypedArray(),
                modes.indexOf(current),
            ) { dialog, which ->
                val picked = modes[which]
                ThemeMode.save(this, picked)
                // Takes effect immediately: the delegate swaps the resource
                // bucket and recreates the activity for us.
                ThemeMode.apply(picked)
                dialog.dismiss()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    // ------------------------------------------------------------- presets ---

    /**
     * The file picker for an imported preset. Registered as a property so it
     * exists before the activity is started, which is what the contract API
     * requires.
     */
    private val pickPreset = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        val text = try {
            contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
        } catch (t: Throwable) {
            null
        }
        if (text.isNullOrBlank()) {
            Toast.makeText(this, "Could not read that file", Toast.LENGTH_LONG).show()
        } else {
            handlePresetText(text)
        }
    }

    /**
     * Share what this app actually switched off, as a preset another phone or
     * the command line tools can read.
     */
    private fun exportPreset() {
        val packages = backup.stillOff()
        if (packages.isEmpty()) {
            Toast.makeText(
                this, "Nothing is switched off yet - there is nothing to save",
                Toast.LENGTH_LONG,
            ).show()
            return
        }
        try {
            val preset = Preset.build(
                name = Build.MANUFACTURER + "-" + Build.MODEL,
                packages = packages,
                description = "Switched off with CYM on " +
                    Build.MANUFACTURER + " " + Build.MODEL +
                    ", Android " + Build.VERSION.RELEASE,
                brand = brand.key,
                mode = "disable",
            )
            val file = Preset.writeForShare(this, preset)
            val uri = FileProvider.getUriForFile(this, packageName + ".files", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Export preset"))
        } catch (t: Throwable) {
            Toast.makeText(this, "Could not export: " + t.message, Toast.LENGTH_LONG).show()
        }
    }

    private fun chooseImportSource() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Import a preset")
            .setItems(arrayOf("From a file", "From the clipboard")) { _, which ->
                if (which == 0) {
                    // Some providers mislabel .json, so accept anything and let
                    // the parser be the judge.
                    pickPreset.launch(arrayOf("*/*"))
                } else {
                    val clip = (getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager)
                        .primaryClip
                    val text = if (clip != null && clip.itemCount > 0) {
                        clip.getItemAt(0).coerceToText(this).toString()
                    } else {
                        ""
                    }
                    if (text.isBlank()) {
                        Toast.makeText(this, "The clipboard is empty", Toast.LENGTH_LONG).show()
                    } else {
                        handlePresetText(text)
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * Parse, then explain, then tick boxes. Importing a preset never changes
     * anything on the phone: it selects what the guard allows, and the normal
     * guarded flow still has to be run deliberately afterwards.
     */
    private fun handlePresetText(text: String) {
        when (val outcome = Preset.parse(text)) {
            is Preset.Outcome.Refused -> MaterialAlertDialogBuilder(this)
                .setTitle("Preset refused")
                .setMessage(
                    outcome.why + "\n\nNothing was imported and nothing on the phone " +
                        "was touched."
                )
                .setPositiveButton("Close", null)
                .show()

            is Preset.Outcome.Ok -> showPresetPlan(outcome.preset)
        }
    }

    private fun showPresetPlan(preset: Preset.Data) {
        val installedApps = packageManager.getInstalledApplications(0)
        val systemApps = installedApps.filter { it.flags and ApplicationInfo.FLAG_SYSTEM != 0 }
        val installed = systemApps.map { it.packageName }.toSet()
        val disabled = systemApps.filter { !it.enabled }.map { it.packageName }.toSet()
        val regular = installedApps.map { it.packageName }.toSet() - installed

        val res = Preset.resolve(preset, db, liveState(), installed, disabled)
        val notInstalled = res.notInstalled.filter { it !in regular }
        val leftAlone = res.notInstalled.filter { it in regular }

        val sb = StringBuilder()
        if (preset.description.isNotBlank()) sb.append(preset.description).append("\n\n")
        sb.append(preset.packages.size).append(" packages in this preset.\n")

        if (res.ready.isNotEmpty()) {
            sb.append("\nWill be selected (").append(res.ready.size).append("):\n")
            for (p in res.ready.take(20)) {
                sb.append("  ").append(p.name.ifBlank { p.id })
                    .append(" [").append(p.safety).append("]\n")
            }
            if (res.ready.size > 20) sb.append("  ... and ")
                .append(res.ready.size - 20).append(" more\n")
        }
        if (res.refused.isNotEmpty()) {
            sb.append("\nRefused by the guard (").append(res.refused.size)
                .append(") - no flag overrides this:\n")
            for ((id, why) in res.refused.take(10)) {
                sb.append("  ").append(id).append(" - ").append(why).append("\n")
            }
            if (res.refused.size > 10) sb.append("  ... and ")
                .append(res.refused.size - 10).append(" more\n")
        }
        if (res.readyUnknown.isNotEmpty()) {
            sb.append("\nNot in the database (").append(res.readyUnknown.size)
                .append(") - unrated, so not selected:\n")
            for (id in res.readyUnknown.take(10)) sb.append("  ").append(id).append("\n")
            if (res.readyUnknown.size > 10) sb.append("  ... and ")
                .append(res.readyUnknown.size - 10).append(" more\n")
        }
        if (res.alreadyOff.isNotEmpty()) {
            sb.append("\nAlready off: ").append(res.alreadyOff.size).append("\n")
        }
        if (leftAlone.isNotEmpty()) {
            sb.append("\nRegular apps, left alone: ").append(leftAlone.size)
                .append(" - not system apps, so a removal could not be undone.\n")
        }
        if (notInstalled.isNotEmpty()) {
            sb.append("\nNot on this phone: ").append(notInstalled.size)
                .append(" - this preset came from a different model.\n")
        }

        val selectable = res.ready.map { it.id }.toSet()
        val builder = MaterialAlertDialogBuilder(this)
            .setTitle("Preset: " + preset.name)
            .setMessage(sb.toString())
            .setNegativeButton("Cancel", null)

        if (selectable.isEmpty()) {
            builder.setPositiveButton("Close", null)
        } else {
            builder.setPositiveButton("Select " + selectable.size) { _, _ ->
                var ticked = 0
                for (row in all) {
                    if (row.actionable && selectable.contains(row.id)) {
                        row.selected = true
                        ticked++
                    }
                }
                searchInput.setText("")
                filter = Filter.SELECTED
                syncFilterChips()
                header.setExpanded(true)
                applyFilter(scrollToTop = true)
                Toast.makeText(
                    this, "Selected " + ticked + " app(s) - review, then switch off",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        builder.show()
    }

    private fun exportBackup() {
        try {
            backup.captureSnapshot(brand)
            val file = backup.exportText()
            val uri = FileProvider.getUriForFile(this, packageName + ".files", file)
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(send, "Export backup"))
        } catch (t: Throwable) {
            Toast.makeText(this, "Could not export: " + t.message, Toast.LENGTH_LONG).show()
        }
    }

    // --------------------------------------------------------------- adapter --

    private inner class Adapter : RecyclerView.Adapter<Adapter.Holder>() {

        // Resolved once per adapter instead of once per badge per bind. Each of
        // these was a resources or ContextCompat lookup inside the scroll path.
        private val density = resources.displayMetrics.density
        private val transparent = android.content.res.ColorStateList.valueOf(
            android.graphics.Color.TRANSPARENT
        )
        private val tints = HashMap<Int, android.content.res.ColorStateList>()
        private val icons = LruCache<String, Drawable>(96)

        private fun tint(res: Int): android.content.res.ColorStateList = tints.getOrPut(res) {
            android.content.res.ColorStateList.valueOf(
                androidx.core.content.ContextCompat.getColor(this@MainActivity, res)
            )
        }

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val card: MaterialCardView = view.findViewById(R.id.card)
            val check: MaterialCheckBox = view.findViewById(R.id.check)
            val name: TextView = view.findViewById(R.id.name)
            val icon: ImageView = view.findViewById(R.id.packageIcon)
            val pkg: TextView = view.findViewById(R.id.pkg)
            val impact: TextView = view.findViewById(R.id.impact)
            val badges: ChipGroup = view.findViewById(R.id.badges)

            // A row carries at most two badges: the safety rating, and the
            // impact band when the row is actionable. They are built once here
            // and re-labelled on bind. Building them inside onBindViewHolder
            // meant constructing Material Chip views - attribute resolution,
            // colour state lists, density maths - for every row that scrolled
            // into view, which is the one thing a bind must not do.
            val safetyChip: Chip = newBadge().also { badges.addView(it) }
            val priorityChip: Chip = newBadge().also { badges.addView(it) }
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(LayoutInflater.from(parent.context).inflate(R.layout.row_package, parent, false))

        override fun getItemCount(): Int = shown.size

        /**
         * Badges carry colour as reinforcement, never as the only signal: the
         * label still says "High impact" or "Expert" in words, which is the
         * skill's colour-not-only accessibility rule.
         */
        private fun newBadge(): Chip = Chip(this@MainActivity).apply {
            isClickable = false
            isCheckable = false
            // Inline labels, not tap targets: without this they render
            // at full 48dp touch-target height and dwarf the row.
            setEnsureMinTouchTargetSize(false)
            chipMinHeight = density * 26f
            chipStartPadding = density * 2f
            chipEndPadding = density * 2f
            chipStrokeWidth = 0f
            textSize = 11f
            chipBackgroundColor = tint(R.color.glass_fill)
        }

        /** Re-label an existing badge. No allocation beyond the text itself. */
        private fun setBadge(chip: Chip, label: String, colourRes: Int) {
            val colours = tint(colourRes)
            chip.text = label
            chip.chipStrokeColor = colours
            chip.setTextColor(colours)
            chip.visibility = View.VISIBLE
        }

        private fun safetyTint(safety: String): Int = when (safety) {
            "Recommended" -> R.color.cym_foreground
            "Advanced" -> R.color.cym_foreground
            else -> R.color.cym_warning
        }

        private fun priorityTint(p: Priority): Int = when (p) {
            Priority.HIGH -> R.color.cym_muted_foreground
            Priority.MEDIUM -> R.color.cym_muted_foreground
            Priority.LOW -> R.color.cym_muted_foreground
        }

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = shown[position]
            holder.name.text = row.entry.name
            holder.pkg.text = row.id
            holder.pkg.visibility = if (row.entry.name == row.id) View.GONE else View.VISIBLE
            holder.icon.setImageDrawable(icons.get(row.id) ?: loadIcon(row.id))

            val status = when {
                row.alreadyOff -> "Disabled"
                row.unrated -> "Unrated"
                !row.actionable -> "Protected"
                else -> row.entry.safety
            }
            val statusColor = if (row.actionable) safetyTint(row.entry.safety)
                else R.color.cym_muted_foreground
            setBadge(holder.safetyChip, status, statusColor)
            if (row.actionable) {
                setBadge(holder.priorityChip, row.priority.label, priorityTint(row.priority))
            } else {
                holder.priorityChip.visibility = View.GONE
            }

            holder.impact.text = when {
                row.actionable -> "If disabled: " + row.entry.ifRemoved
                row.alreadyOff && row.entry.description.isNotBlank() -> row.entry.description
                row.unrated -> "No database rating for this package."
                row.blockedBecause != null -> row.blockedBecause
                else -> ""
            }
            holder.impact.visibility = if (holder.impact.text.isEmpty()) View.GONE else View.VISIBLE
            holder.card.setOnClickListener { showPackageDetails(row) }
            holder.check.visibility = if (row.actionable) View.VISIBLE else View.GONE
            holder.check.contentDescription = getString(R.string.select_package, row.entry.name)
            holder.check.isChecked = row.selected
            showSelection(holder, row)
            holder.check.setOnClickListener {
                if (changingPackages.get()) {
                    holder.check.isChecked = row.selected
                    return@setOnClickListener
                }
                row.selected = holder.check.isChecked
                showSelection(holder, row)
                if (filter == Filter.SELECTED) applyFilter() else updateActionBar()
            }
        }

        private fun loadIcon(pkg: String): Drawable {
            val icon = try {
                packageManager.getApplicationIcon(pkg)
            } catch (_: PackageManager.NameNotFoundException) {
                packageManager.defaultActivityIcon
            }
            icons.put(pkg, icon)
            return icon
        }

        private fun showSelection(holder: Holder, row: Row) {
            holder.card.strokeWidth = if (row.selected) (density * 1f).toInt() else 0
            holder.card.strokeColor = tint(if (row.selected) R.color.cym_accent else R.color.cym_border).defaultColor
        }
    }
}
