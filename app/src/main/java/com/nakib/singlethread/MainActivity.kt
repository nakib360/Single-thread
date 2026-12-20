package com.nakib.singlethread

import android.app.Activity
import android.app.AlertDialog
import android.app.AlarmManager
import android.app.AppOpsManager
import android.content.ComponentName
import android.content.Intent
import android.graphics.Color
import android.graphics.Typeface
import android.content.res.ColorStateList
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.net.ConnectivityManager
import android.net.Uri
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast

/**
 * Production-style setup screen, built with plain views (no heavy UI
 * libraries — 2 GB phone): grouped white cards on a soft background,
 * one accent colour, 8dp spacing grid, thin Lucide-style icons.
 */
class MainActivity : Activity() {

    private var bn = true
    private lateinit var statusTitle: TextView
    private lateinit var statusSub: TextView
    private lateinit var statusDot: View
    private lateinit var toggleBtn: Button
    private lateinit var usageRow: LinearLayout
    private lateinit var batteryRow: LinearLayout
    private lateinit var alwaysOnRow: LinearLayout
    private lateinit var autoStartRow: LinearLayout
    private lateinit var exactAlarmRow: LinearLayout
    private var lastReviveAt = 0L
    private val statusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private val statusLoop = object : Runnable {
        override fun run() {
            if (::statusTitle.isInitialized) refreshStatus()
            statusHandler.postDelayed(this, 2_000L)
        }
    }
    private var updateDialog: AlertDialog? = null
    private var updateDownloading = false
    private var pendingUpdateVersion: String? = null
    private var awaitingInstallPermission = false
    private lateinit var whitelistList: LinearLayout
    private var allApps: List<Pair<String, String>> = emptyList()
    private var searchQuery = ""

    private fun t(bangla: String, english: String) = if (bn) bangla else english
    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private val ink = Color.parseColor("#1B2521")
    private val muted = Color.parseColor("#67736D")
    private val accent = Color.parseColor("#0F6E5C")
    private val accentSoft = Color.parseColor("#E7F0EC")
    private val warn = Color.parseColor("#B45309")
    private val warnSoft = Color.parseColor("#FEF3C7")
    private val line = Color.parseColor("#E8ECE9")
    private val page = Color.parseColor("#F4F6F5")

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        bn = Prefs.bangla(this)
        allApps = launchableApps()
        buildUi()
        // Auto-update: daily alarm + app-open check (at most once
        // per 24 h). A known update pops up in the centre of the
        // app; the guard path never waits on this.
        UpdateCheck.scheduleDaily(this)
        UpdateCheck.maybeRequestNotificationPermission(this)
        UpdateCheck.maybeCheck(this, onUpdate = { version ->
            showUpdatePopup(version)
        })
    }

    override fun onResume() {
        super.onResume()
        if (awaitingInstallPermission) {
            awaitingInstallPermission = false
            val version = pendingUpdateVersion
            if (version != null && UpdateCheck.canInstall(this)) {
                startPopupDownload(version)
            }
        }
        // Opening the app is itself a revive path: if the guard was
        // killed in background, restart it right away (foreground
        // start is always allowed) instead of showing a false ON.
        maybeRevive()
        if (::statusTitle.isInitialized) refreshStatus()
        statusHandler.removeCallbacks(statusLoop)
        statusHandler.postDelayed(statusLoop, 2_000L)
    }

    override fun onPause() {
        statusHandler.removeCallbacks(statusLoop)
        super.onPause()
    }

    /** True only if the guard service is provably running now. */
    private fun guardAlive(): Boolean {
        if (ThreadVpnService.alive) return true
        val hb = Prefs.heartbeat(this)
        val age = System.currentTimeMillis() - hb
        return hb > 0L && age in 0..20_000L
    }

    private fun maybeRevive() {
        if (!Prefs.enabled(this) || guardAlive()) return
        val now = System.currentTimeMillis()
        if (now - lastReviveAt < 8_000L) return
        lastReviveAt = now
        if (VpnService.prepare(this) == null) {
            runCatching { ThreadVpnService.start(this) }
        }
        GuardJobService.schedulePeriodic(this)
    }

    // ------------------------------------------------------------ building

    private fun card(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(Color.WHITE)
            cornerRadius = dp(14).toFloat()
        }
        elevation = dp(1).toFloat()
        setPadding(dp(18), dp(18), dp(18), dp(18))
        layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
            bottomMargin = dp(14)
        }
    }

    private fun sectionTitle(text: String, iconRes: Int): LinearLayout =
        LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(ImageView(this@MainActivity).apply {
                setImageResource(iconRes)
                setColorFilter(muted)
                layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
            })
            addView(TextView(this@MainActivity).apply {
                this.text = text
                textSize = 13.5f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(muted)
                setPadding(dp(7), 0, 0, 0)
            })
            setPadding(0, 0, 0, dp(12))
        }

    private fun bodyText(text: String, size: Float = 13.5f): TextView =
        TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(muted)
            setLineSpacing(0f, 1.35f)
        }

    private fun pillButton(text: String, filled: Boolean, onClick: () -> Unit): Button =
        Button(this).apply {
            this.text = text
            textSize = 14f
            isAllCaps = false
            stateListAnimator = null
            val shape = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                if (filled) setColor(accent)
                else {
                    setColor(Color.TRANSPARENT)
                    setStroke(dp(1), Color.parseColor("#C9D4CF"))
                }
            }
            background = RippleDrawable(
                ColorStateList.valueOf(
                    if (filled) Color.parseColor("#33FFFFFF")
                    else Color.parseColor("#140F6E5C")),
                shape, shape)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(if (filled) Color.WHITE else ink)
            setPadding(dp(16), dp(10), dp(16), dp(10))
            setOnClickListener { onClick() }
        }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(page)
            setPadding(dp(18), dp(22), dp(18), dp(18))
        }

        // Header: shield mark + title + language pill.
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), 0, dp(2), dp(20))
        }
        header.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                setColor(accentSoft)
                cornerRadius = dp(12).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            addView(ImageView(this@MainActivity).apply {
                setImageResource(R.drawable.ic_shield)
                layoutParams = LinearLayout.LayoutParams(dp(30), dp(30))
            })
        })
        header.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(TextView(this@MainActivity).apply {
                text = "Single Thread"
                textSize = 20f
                letterSpacing = -0.01f
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
                setTextColor(ink)
            })
            addView(bodyText(
                t("একবারে শুধু সামনের অ্যাপ internet পাবে",
                    "Only the foreground app gets internet"), 13f))
        })
        header.addView(pillButton(if (bn) "EN" else "বাংলা", filled = false) {
            bn = !bn
            Prefs.setBangla(this, bn)
            buildUi()
        })
        root.addView(header)

        // Status card.
        val statusCard = card()
        val statusRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(10), dp(10))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(muted)
            }
        }
        statusRow.addView(statusDot)
        statusTitle = TextView(this).apply {
            textSize = 17.5f
            letterSpacing = -0.01f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(ink)
            setPadding(dp(10), 0, 0, 0)
        }
        statusRow.addView(statusTitle)
        statusCard.addView(statusRow)
        statusSub = bodyText("", 13.5f).apply { setPadding(dp(20), dp(5), 0, dp(16)) }
        statusCard.addView(statusSub)
        toggleBtn = pillButton("", filled = true) { onToggle() }.apply {
            // Long-press always turns the guard fully OFF, even in
            // the dead-but-enabled state where tap means restart —
            // otherwise a revoked consent left no way to stop the
            // revive attempts.
            setOnLongClickListener {
                if (Prefs.enabled(this@MainActivity)) {
                    Prefs.setEnabled(this@MainActivity, false)
                    ThreadVpnService.stop(this@MainActivity)
                    refreshStatus()
                    true
                } else false
            }
            layoutParams = LinearLayout.LayoutParams(-1, dp(50))
            textSize = 15.5f
        }
        statusCard.addView(toggleBtn)
        root.addView(statusCard)

        // Setup checklist card.
        val setup = card()
        setup.addView(sectionTitle(
            t("সেটআপ", "Setup"), R.drawable.ic_check))
        usageRow = checklistRow(
            t("Usage access অনুমতি", "Usage access permission"),
            t("কোন অ্যাপ সামনে আছে বুঝতে লাগবে",
                "Needed to see which app is in front")
        ) {
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
        }
        setup.addView(usageRow)
        setup.addView(divider())
        batteryRow = checklistRow(
            t("ব্যাটারি সীমা ছাড়", "Battery restriction exemption"),
            t("ফোন যাতে পেছনে guard বন্ধ করে না দেয়",
                "So the phone does not kill the guard in background")
        ) { requestBatteryExemption() }
        setup.addView(batteryRow)
        setup.addView(divider())
        alwaysOnRow = checklistRow(
            t("Always-on VPN চালু করো", "Turn on Always-on VPN"),
            t("সবচেয়ে শক্ত সুরক্ষা: Settings → Network → VPN → Single Thread → " +
                "Always-on চালু করো। তাহলে app clear করলেও, ফোন restart হলেও " +
                "system নিজে guard চালু রাখবে। \"Block connections without VPN\" " +
                "চালু কোরো না।",
                "Strongest protection: Settings → Network → VPN → Single Thread → " +
                "turn on Always-on. Then even clearing the app or restarting " +
                "the phone cannot stop the guard — the system keeps it running. " +
                "Do not enable \"Block connections without VPN\".")
        ) {
            runCatching {
                startActivity(Intent(Settings.ACTION_VPN_SETTINGS))
            }.onFailure {
                startActivity(Intent(
                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:$packageName")))
            }
        }
        setup.addView(alwaysOnRow)
        setup.addView(divider())
        exactAlarmRow = checklistRow(
            t("Exact alarm অনুমতি", "Exact alarm permission"),
            t("Guard মারা গেলে নিজে ফিরে আসতে লাগবে। Tap করে Allow দাও।",
                "Lets the guard resurrect itself after a kill. Tap and allow.")
        ) {
            runCatching {
                startActivity(Intent(
                    Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                    Uri.parse("package:$packageName")))
            }.onFailure {
                runCatching {
                    startActivity(Intent(
                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:$packageName")))
                }
            }
        }
        setup.addView(exactAlarmRow)
        setup.addView(divider())
        autoStartRow = checklistRow(
            t("Auto-start অনুমতি (Realme)", "Auto-start permission (Realme)"),
            t("Realme/ColorOS যাতে পেছনে guard মেরে না ফেলে, Auto-start তালিকায় " +
                "Single Thread চালু রাখো। Tap করলেই সেই পেজ খুলবে।",
                "Allow Single Thread in the Auto-start list so Realme/ColorOS " +
                "does not kill the guard in the background. Tap to open that page.")
        ) {
            Prefs.setAutoStartConfirmed(this, true)
            openAutoStartSettings()
        }
        setup.addView(autoStartRow)
        root.addView(setup)

        // Whitelist card.
        val white = card()
        white.addView(sectionTitle(
            t("ছাড়ের তালিকা", "Whitelist"), R.drawable.ic_list))
        white.addView(bodyText(t(
            "এরা সবসময় internet পাবে, সামনে না থাকলেও (যেমন WhatsApp)।",
            "These always get internet, even in background (e.g. WhatsApp)."
        )).apply { setPadding(0, 0, 0, dp(12)) })
        white.addView(EditText(this).apply {
            hint = t("অ্যাপ খুঁজো…", "Search apps…")
            textSize = 14f
            setTextColor(ink)
            setHintTextColor(muted)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#EFF2F0"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
            layoutParams = LinearLayout.LayoutParams(-1, -2).apply {
                bottomMargin = dp(6)
            }
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) {
                    searchQuery = s?.toString()?.trim()?.lowercase() ?: ""
                    renderWhitelist()
                }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        })
        whitelistList = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }
        white.addView(whitelistList)
        root.addView(white)

        // Updates card: auto-update toggle + manual check.
        val updates = card()
        updates.addView(sectionTitle(
            t("আপডেট", "Updates"), android.R.drawable.stat_sys_download))
        val updateRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        updateRow.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(TextView(this@MainActivity).apply {
                text = t("Auto-update যাচাই", "Auto-update check")
                textSize = 15f
                setTextColor(ink)
                setPadding(0, 0, 0, dp(2))
            })
            addView(bodyText(t(
                "দিনে একবার নতুন version আছে কিনা দেখে। থাকলে notification " +
                    "আসবে, আর অ্যাপে ঢুকলে popup দেখাবে।",
                "Checks once a day for a new version. If one exists " +
                    "you get a notification, and a popup when you " +
                    "open the app."), 13f))
        })
        updateRow.addView(Switch(this).apply {
            thumbTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked),
                    intArrayOf()),
                intArrayOf(Color.WHITE, Color.parseColor("#FAFAFA")))
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked),
                    intArrayOf()),
                intArrayOf(accent, Color.parseColor("#CBD3CF")))
            isChecked = Prefs.updateCheckOn(this@MainActivity)
            setOnCheckedChangeListener { _, on ->
                Prefs.setUpdateCheckOn(this@MainActivity, on)
                UpdateCheck.scheduleDaily(this@MainActivity)
                if (on) {
                    UpdateCheck.maybeRequestNotificationPermission(
                        this@MainActivity)
                    UpdateCheck.maybeCheck(this@MainActivity,
                        force = true,
                        onUpdate = { v -> showUpdatePopup(v) })
                }
            }
        })
        updates.addView(updateRow)
        updates.addView(divider())
        val checkRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        checkRow.addView(bodyText(
            "Single Thread ${UpdateCheck.currentVersion(this@MainActivity)}", 13.5f)
            .apply { layoutParams = LinearLayout.LayoutParams(0, -2, 1f) })
        checkRow.addView(pillButton(
            t("এখনই যাচাই করো", "Check now"), filled = false) {
            Toast.makeText(this, "Checking for updates…",
                Toast.LENGTH_SHORT).show()
            UpdateCheck.maybeCheck(this, force = true,
                onResult = { message ->
                    Toast.makeText(this, message,
                        Toast.LENGTH_LONG).show()
                },
                onUpdate = { v -> showUpdatePopup(v, force = true) })
        })
        updates.addView(checkRow)
        root.addView(updates)

        // DNS note + version footer.
        val dns = card()
        dns.addView(sectionTitle("DNS", R.drawable.ic_globe))
        dns.addView(bodyText(t(
            "DNS-এ কোনো হাত দেওয়া হয় না — ফোনে যে DNS / Private DNS " +
                "দেওয়া আছে (AdGuard, Cloudflare, অটোমেটিক, বন্ধ — যাই হোক), " +
                "সেটাই চলবে। আটকানো অ্যাপের নিজের DNS-ও আটকানো হয় না।",
            "DNS is never touched — whatever DNS / Private DNS the phone " +
                "has (AdGuard, Cloudflare, Automatic, Off) keeps working. " +
                "Even a blocked app's own DNS is never blocked."
        )))
        root.addView(dns)

        // About card, same pattern as HalkaBoard: a GitHub row
        // (title "GitHub", subtitle "Source code on GitHub",
        // chevron) that opens the repo. No developer name.
        val about = card()
        about.addView(sectionTitle(
            t("সম্পর্কে", "About"), R.drawable.ic_shield))
        val repoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            val tv = android.util.TypedValue()
            theme.resolveAttribute(
                android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
            setOnClickListener {
                runCatching {
                    startActivity(Intent(
                        Intent.ACTION_VIEW,
                        Uri.parse(
                            "https://github.com/nakib360/Single-thread")))
                }.onFailure {
                    Toast.makeText(this@MainActivity,
                        "Could not open the link",
                        Toast.LENGTH_SHORT).show()
                }
            }
        }
        repoRow.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(TextView(this@MainActivity).apply {
                text = "GitHub"
                textSize = 15f
                setTextColor(ink)
                setPadding(0, 0, 0, dp(2))
            })
            addView(bodyText(
                t("GitHub-এ সোর্স কোড", "Source code on GitHub"), 13f))
        })
        repoRow.addView(TextView(this).apply {
            text = "›"
            textSize = 22f
            setTextColor(muted)
            setPadding(dp(10), 0, 0, 0)
        })
        about.addView(repoRow)
        root.addView(about)

        root.addView(TextView(this).apply {
            text = "Single Thread · ${UpdateCheck.currentVersion(this@MainActivity)}"
            textSize = 11.5f
            setTextColor(muted)
            gravity = Gravity.CENTER
            setPadding(0, dp(4), 0, dp(8))
        })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(page)
            addView(root)
        })
        renderWhitelist()
        refreshStatus()
    }

    private fun divider(): View = View(this).apply {
        setBackgroundColor(line)
        layoutParams = LinearLayout.LayoutParams(-1, dp(1)).apply {
            topMargin = dp(12)
            bottomMargin = dp(12)
        }
    }

    private fun checklistRow(
        title: String, sub: String, onFix: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            val tv = android.util.TypedValue()
            theme.resolveAttribute(
                android.R.attr.selectableItemBackground, tv, true)
            setBackgroundResource(tv.resourceId)
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
            addView(TextView(this@MainActivity).apply {
                text = title
                textSize = 15f
                setTextColor(ink)
                setPadding(0, 0, 0, dp(2))
            })
            addView(bodyText(sub, 13f))
        }
        row.addView(texts)
        row.addView(ImageView(this).apply {
            setImageResource(R.drawable.ic_alert)
            tag = "state-icon"
            layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                leftMargin = dp(10)
            }
        })
        row.setOnClickListener { onFix() }
        return row
    }

    private fun setRowState(row: LinearLayout, ok: Boolean) {
        val icon = row.findViewWithTag<ImageView>("state-icon") ?: return
        icon.setImageResource(if (ok) R.drawable.ic_check else R.drawable.ic_alert)
        icon.setColorFilter(if (ok) accent else warn)
        row.alpha = if (ok) 0.72f else 1f
    }

    private fun renderWhitelist() {
        if (!::whitelistList.isInitialized) return
        whitelistList.removeAllViews()
        val whitelist = Prefs.whitelist(this)
        val shown = allApps.filter {
            searchQuery.isEmpty() || it.first.lowercase().contains(searchQuery)
        }.sortedWith(
            compareByDescending<Pair<String, String>> { it.second in whitelist }
                .thenBy { it.first.lowercase() }
        )
        if (shown.isEmpty()) {
            whitelistList.addView(bodyText(
                t("কোনো অ্যাপ পাওয়া যায়নি", "No app found")))
            return
        }
        // Cap rendered rows (icons are bitmaps): whitelist first,
        // search finds the rest. Keeps the setup screen light.
        for ((label, pkg) in shown.take(80)) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, dp(9), 0, dp(9))
            }
            row.addView(ImageView(this).apply {
                runCatching { setImageDrawable(packageManager.getApplicationIcon(pkg)) }
                layoutParams = LinearLayout.LayoutParams(dp(38), dp(38))
            })
            row.addView(TextView(this).apply {
                text = label
                textSize = 15f
                setTextColor(ink)
                setPadding(dp(12), 0, dp(8), 0)
                layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            row.addView(Switch(this).apply {
                thumbTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked),
                        intArrayOf()),
                    intArrayOf(Color.WHITE, Color.parseColor("#FAFAFA")))
                trackTintList = ColorStateList(
                    arrayOf(intArrayOf(android.R.attr.state_checked),
                        intArrayOf()),
                    intArrayOf(accent, Color.parseColor("#CBD3CF")))
                isChecked = pkg in whitelist
                setOnCheckedChangeListener { _, on ->
                    Prefs.setWhitelisted(this@MainActivity, pkg, on)
                }
            })
            whitelistList.addView(row)
        }
        if (shown.size > 80) {
            whitelistList.addView(bodyText(t(
                "আরও ${shown.size - 80}টা অ্যাপ আছে — খুঁজে বের করো",
                "${shown.size - 80} more apps — use search"
            )).apply { setPadding(0, dp(8), 0, 0) })
        }
    }

    // -------------------------------------------------------------- status

    private fun launchableApps(): List<Pair<String, String>> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        // Home / launcher / recents surfaces are not apps the user
        // can whitelist, and their names (e.g. the ColorOS recents
        // component) must never show in this list.
        val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
        val homePkgs = runCatching {
            packageManager.queryIntentActivities(
                homeIntent, android.content.pm.PackageManager.MATCH_ALL
            ).mapNotNull { it.activityInfo?.packageName }.toSet()
        }.getOrDefault(emptySet())
        return packageManager.queryIntentActivities(intent, 0)
            .map { it.loadLabel(packageManager).toString() to it.activityInfo.packageName }
            .filter { it.second != packageName }
            .filter { it.second !in homePkgs }
            .filter { !ForegroundTracker.isHomeSurface(it.second, it.first) }
            .distinctBy { it.second }
            .sortedBy { it.first.lowercase() }
    }

    private fun hasUsageAccess(): Boolean {
        val ops = getSystemService(AppOpsManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        val mode = ops.checkOpNoThrow(
            AppOpsManager.OPSTR_GET_USAGE_STATS,
            android.os.Process.myUid(), packageName
        )
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun batteryExempt(): Boolean {
        val pm = getSystemService(PowerManager::class.java) ?: return false
        return pm.isIgnoringBatteryOptimizations(packageName)
    }

    private fun refreshStatus() {
        val on = Prefs.enabled(this)
        val usage = hasUsageAccess()
        val alive = guardAlive()
        if (on && !alive) maybeRevive()
        when {
            on && !alive -> {
                // Enabled on paper but the service is dead (OEM kill
                // on recents clear). Say so, and revive above.
                statusTitle.text = t("Guard বন্ধ হয়ে গেছে", "Guard was stopped")
                statusSub.text = t(
                    "ফোন পেছনে guard মেরে ফেলেছে। আবার চালু করার চেষ্টা হচ্ছে — " +
                        "স্থায়ী সমাধান: নিচে Always-on VPN আর Auto-start চালু করো।",
                    "The phone killed the guard in the background. Restarting " +
                        "now — for a permanent fix, turn on Always-on VPN " +
                        "and Auto-start below.")
                setDot(warn)
            }
            on && !usage -> {
                statusTitle.text = t("Guard থেমে আছে", "Guard paused")
                statusSub.text = t(
                    "Usage access অনুমতি দিলেই আবার চালু হবে। ততক্ষণ সব অ্যাপ internet পাচ্ছে।",
                    "Grant Usage access to resume. Until then every app is online.")
                setDot(warn)
            }
            on -> {
                statusTitle.text = t("Guard চালু আছে", "Guard is ON")
                statusSub.text = t(
                    "শুধু সামনের অ্যাপ আর ছাড়ের তালিকা internet পাচ্ছে।",
                    "Only the foreground app and whitelist are online.")
                setDot(accent)
            }
            else -> {
                statusTitle.text = t("Guard বন্ধ আছে", "Guard is OFF")
                statusSub.text = t(
                    "চালু করলে data অন করলেই sync-ঝড়ে ফোন freeze হবে না।",
                    "Turn it on so turning data on won't freeze the phone.")
                setDot(muted)
            }
        }
        toggleBtn.text = when {
            on && !alive -> t("আবার চালু করো", "Restart guard")
            on -> t("বন্ধ করো", "Turn OFF")
            else -> t("চালু করো", "Turn ON")
        }
        if (::usageRow.isInitialized) setRowState(usageRow, usage)
        if (::batteryRow.isInitialized) setRowState(batteryRow, batteryExempt())
        if (::alwaysOnRow.isInitialized) {
            setRowState(alwaysOnRow, alwaysOnVpnOn())
        }
        if (::autoStartRow.isInitialized) {
            // No API can read ColorOS auto-start state; never show a
            // false warning once the user confirmed it here.
            setRowState(autoStartRow, Prefs.autoStartConfirmed(this))
        }
        if (::exactAlarmRow.isInitialized) {
            setRowState(exactAlarmRow, exactAlarmsOk())
        }
    }

    /**
     * Real Always-on state from the system, not a saved guess:
     * ConnectivityManager.getAlwaysOnVpnPackage() (API 29+) returns
     * the package the user set as Always-on VPN, or null.
     */
    private fun alwaysOnVpnOn(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java)
        // getAlwaysOnVpnPackage() is a hidden system API, so it is
        // read reflectively; if that ever fails we fall back to the
        // state the service itself reported via VpnService.isAlwaysOn().
        val pkg = runCatching {
            cm?.javaClass?.getMethod("getAlwaysOnVpnPackage")
                ?.invoke(cm) as? String
        }.getOrNull()
        if (pkg != null) return pkg == packageName
        return Prefs.alwaysOn(this)
    }

    private fun exactAlarmsOk(): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        val am = getSystemService(AlarmManager::class.java) ?: return false
        return runCatching { am.canScheduleExactAlarms() }.getOrDefault(false)
    }

    private fun setDot(color: Int) {
        statusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun requestBatteryExemption() {
        if (batteryExempt()) {
            Toast.makeText(this,
                t("ইতিমধ্যে ছাড় দেওয়া আছে", "Already exempt"),
                Toast.LENGTH_SHORT).show()
            return
        }
        runCatching {
            startActivity(Intent(
                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                Uri.parse("package:$packageName")))
        }.onFailure {
            runCatching {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            }
        }
    }


    /** Realme/ColorOS auto-start manager, with fallbacks. */
    private fun openAutoStartSettings() {
        val candidates = listOf(
            "com.coloros.safecenter" to
                "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.coloros.safecenter" to
                "com.coloros.safecenter.startupapp.StartupAppListActivity",
            "com.oplus.safecenter" to
                "com.oplus.safecenter.permission.startup.StartupAppListActivity",
            "com.coloros.safecenter" to
                "com.coloros.safecenter.permission.PermissionManagerActivity",
            "com.oplus.safecenter" to
                "com.oplus.safecenter.startupapp.StartupAppListActivity",
            "com.oplus.safecenter" to
                "com.oplus.safecenter.permission.PermissionManagerActivity",
            "com.coloros.safecenter" to
                "com.coloros.safecenter.permission.startupapp.StartupAppListActivity"
        )
        for ((pkg, cls) in candidates) {
            val ok = runCatching {
                startActivity(Intent().setComponent(ComponentName(pkg, cls)))
            }.isSuccess
            if (ok) return
        }
        runCatching {
            startActivity(Intent(
                Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                Uri.parse("package:$packageName")))
        }
    }

    private fun onToggle() {
        if (Prefs.enabled(this) && !guardAlive()) {
            // Dead guard: the button restarts it, it does not turn
            // the (already dead) guard "off".
            lastReviveAt = 0L
            maybeRevive()
            if (!guardAlive() && VpnService.prepare(this) != null) {
                @Suppress("DEPRECATION")
                startActivityForResult(VpnService.prepare(this), REQ_VPN)
            }
            toggleBtn.postDelayed({ refreshStatus() }, 600)
            refreshStatus()
            return
        }
        if (Prefs.enabled(this)) {
            Prefs.setEnabled(this, false)
            ThreadVpnService.stop(this)
            refreshStatus()
            return
        }
        if (!hasUsageAccess()) {
            Toast.makeText(
                this,
                t("আগে Usage access অনুমতি দাও",
                    "Grant Usage access first"),
                Toast.LENGTH_LONG
            ).show()
            startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            return
        }
        val prepare = VpnService.prepare(this)
        if (prepare != null) {
            @Suppress("DEPRECATION")
            startActivityForResult(prepare, REQ_VPN)
        } else {
            startGuard()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQ_VPN && resultCode == RESULT_OK) startGuard()
    }

    private fun startGuard() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
        }
        ThreadVpnService.start(this)
        // Status flips once the service writes Prefs; refresh shortly.
        toggleBtn.postDelayed({ refreshStatus() }, 400)
        refreshStatus()
    }

    // ------------------------------------------------------- update popup

    /**
     * Centred "Update available" popup (always English). "Update
     * now" downloads with progress inside this same popup, then
     * opens the system installer. "Later" hides it for this
     * version for 24 h.
     */
    private fun showUpdatePopup(version: String, force: Boolean = false) {
        // Stale popup guard: never offer same/older version.
        if (!UpdateCheck.isNewer(version, UpdateCheck.currentVersion(this))) {
            Prefs.setUpdateAvailable(this, null)
            return
        }
        if (isFinishing || isDestroyed) return
        if (!Prefs.updateCheckOn(this)) return
        if (updateDialog?.isShowing == true || updateDownloading) return
        if (!force &&
            Prefs.updateDismissedVersion(this) == version &&
            System.currentTimeMillis() - Prefs.updateDismissedAt(this) <
                24L * 60 * 60 * 1000
        ) return

        val message = TextView(this).apply {
            text = "Your app version is low. A new version is " +
                "available with security fixes and feature " +
                "improvements. Update now to stay protected and " +
                "get the latest improvements."
            textSize = 15f
            setTextColor(ink)
            setLineSpacing(0f, 1.35f)
        }
        val progress = ProgressBar(
            this, null, android.R.attr.progressBarStyleHorizontal
        ).apply {
            max = 100
            progress = 0
            visibility = View.GONE
            // Explicit accent tint + height: the platform default
            // bar can be near-invisible on ColorOS dialogs.
            progressTintList = ColorStateList.valueOf(accent)
            progressBackgroundTintList =
                ColorStateList.valueOf(accentSoft)
            indeterminateTintList = ColorStateList.valueOf(accent)
            minimumHeight = dp(6)
            layoutParams = LinearLayout.LayoutParams(-1, dp(6)).apply {
                topMargin = dp(16)
            }
        }
        val progressText = bodyText("", 13.5f).apply {
            visibility = View.GONE
            setPadding(0, dp(8), 0, 0)
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(8), dp(24), dp(4))
            addView(message)
            addView(progress)
            addView(progressText)
        }

        val dialog = AlertDialog.Builder(this)
            .setTitle("Update available")
            .setView(content)
            .setCancelable(false)
            .setNegativeButton("Later") { _, _ ->
                Prefs.setUpdateDismissed(this, version)
            }
            .setPositiveButton("Update now", null)
            .create()
        dialog.setOnShowListener {
            val updateBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
            val laterBtn = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
            updateBtn.setTextColor(accent)
            laterBtn.setTextColor(muted)
            updateBtn.setOnClickListener {
                if (!UpdateCheck.canInstall(this)) {
                    message.text = "To update itself, Single Thread " +
                        "needs permission to install apps. You can " +
                        "turn this off again in Settings."
                    updateBtn.text = "Open Settings"
                    updateBtn.setOnClickListener {
                        pendingUpdateVersion = version
                        awaitingInstallPermission = true
                        // Keep the popup (and its progress) alive
                        // behind Settings; onResume continues.
                        runCatching {
                            startActivity(Intent(
                                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:$packageName")))
                        }.onFailure {
                            awaitingInstallPermission = false
                            Toast.makeText(this,
                                "Could not open Settings",
                                Toast.LENGTH_SHORT).show()
                        }
                    }
                    return@setOnClickListener
                }
                startPopupDownload(version)
            }
        }
        dialog.setOnDismissListener {
            if (updateDialog === dialog) updateDialog = null
        }
        // Stash views for the download callbacks.
        dialog.window?.decorView?.tag =
            arrayOf(message, progress, progressText)
        updateDialog = dialog
        dialog.show()
    }

    /** Download inside the popup: progress bar + % in the dialog. */
    private fun startPopupDownload(version: String) {
        if (!UpdateCheck.isNewer(version, UpdateCheck.currentVersion(this))) {
            Prefs.setUpdateAvailable(this, null)
            updateDialog?.dismiss()
            return
        }
        val dialog = updateDialog
        if (dialog == null || !dialog.isShowing) {
            // Popup gone (e.g. permission round-trip recreated the
            // activity): fall back to the notification path.
            UpdateCheck.startDownload(this, version)
            return
        }
        if (updateDownloading) return
        updateDownloading = true
        @Suppress("UNCHECKED_CAST")
        val views = dialog.window?.decorView?.tag as? Array<View>
        val message = views?.getOrNull(0) as? TextView
        val progress = views?.getOrNull(1) as? ProgressBar
        val progressText = views?.getOrNull(2) as? TextView
        val updateBtn = dialog.getButton(AlertDialog.BUTTON_POSITIVE)
        val laterBtn = dialog.getButton(AlertDialog.BUTTON_NEGATIVE)
        val startedAt = System.currentTimeMillis()
        message?.text = "Downloading the update…"
        progress?.visibility = View.VISIBLE
        progress?.isIndeterminate = false
        progress?.progress = 0
        progressText?.visibility = View.VISIBLE
        progressText?.text = "Downloading… 0%"
        updateBtn.isEnabled = false
        laterBtn.isEnabled = false
        UpdateCheck.notifyProgress(this, version, -1)

        Thread {
            val file = UpdateCheck.downloadAndVerify(this, version) { pct ->
                UpdateCheck.notifyProgress(this, version, pct)
                runOnUiThread {
                    if (dialog.isShowing) {
                        progress?.isIndeterminate = false
                        progress?.progress = pct
                        progressText?.text = "Downloading… $pct%"
                    }
                }
            }
            runOnUiThread {
                updateDownloading = false
                if (!dialog.isShowing) {
                    // User left; notification path carries on. The
                    // update still started in-app, so relaunch
                    // after it installs.
                    if (file != null) {
                        Prefs.setUpdateRelaunch(this, true)
                        if (!UpdateCheck.install(this, file, version)) {
                            Prefs.setUpdateRelaunch(this, false)
                        }
                    }
                    return@runOnUiThread
                }
                if (file == null) {
                    message?.text = "Download failed. " +
                        "Check your connection and try again."
                    progress?.visibility = View.GONE
                    progressText?.visibility = View.GONE
                    updateBtn.text = "Try again"
                    updateBtn.isEnabled = true
                    laterBtn.isEnabled = true
                    updateBtn.setOnClickListener {
                        startPopupDownload(version)
                    }
                    UpdateCheck.notifyStatus(
                        this, "Download failed",
                        "Check your connection. Tap to try again",
                        retryVersion = version, autoCancel = false)
                } else {
                    progress?.isIndeterminate = false
                    progress?.progress = 100
                    progressText?.text = "Downloading… 100%"
                    message?.text =
                        "Downloaded. Confirm the update to finish."
                    UpdateCheck.notifyProgress(
                        this, version, 100, "Opening installer…")
                    // The APK is small (and a verified copy may be
                    // reused), so the download can finish before
                    // the user ever sees progress. Keep the popup
                    // with its full progress bar on screen briefly,
                    // then hand over to the installer.
                    val shownMs =
                        System.currentTimeMillis() - startedAt
                    val waitMs = (900L - shownMs).coerceAtLeast(350L)
                    progressText?.postDelayed({
                        if (!dialog.isShowing) return@postDelayed
                        progressText.text = "Opening installer…"
                        // Started from inside the app: after the
                        // update installs, come back into the app
                        // instead of being thrown out.
                        Prefs.setUpdateRelaunch(this, true)
                        val ok =
                            UpdateCheck.install(this, file, version)
                        if (ok) {
                            dialog.dismiss()
                        } else {
                            Prefs.setUpdateRelaunch(this, false)
                            message?.text = "Update failed. " +
                                "Could not start the installer."
                            updateBtn.text = "Try again"
                            updateBtn.isEnabled = true
                            laterBtn.isEnabled = true
                            updateBtn.setOnClickListener {
                                startPopupDownload(version)
                            }
                        }
                    }, waitMs)
                }
            }
        }.apply { isDaemon = true; name = "singlethread-popup-download" }
            .start()
    }

    companion object {
        private const val REQ_VPN = 7
        private const val REQ_NOTIF = 8
    }
}
