package com.cfx.quickdial

import android.Manifest
import android.app.AppOpsManager
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.ContactsContract
import android.app.usage.UsageStatsManager
import android.text.SpannableString
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.cardview.widget.CardView
import androidx.core.content.ContextCompat
import org.json.JSONArray
import org.json.JSONObject

class FloatingDialerService : Service() {

    private data class LaunchableApp(
        val label: String,
        val packageName: String,
        val activityName: String,
        val t9Signature: String
    )

    private data class ContactEntry(
        val name: String,
        val phoneNumber: String,
        val photoUri: String?,
        val contactId: Long,
        val lookupKey: String?,
        val t9Signature: String,
        val starred: Boolean,
        val timesContacted: Int,
        val lastTimeContacted: Long
    )

    private data class SearchItem(
        val label: String,
        val t9Signature: String,
        val app: LaunchableApp? = null,
        val contact: ContactEntry? = null
    )

    companion object {
        private const val CACHE_PREF = "app_index_cache"
        private const val CACHE_KEY = "launchable_apps"
        private const val CACHE_KEY_TOP_USED_PACKAGES = "top_used_packages"
        private const val CACHE_KEY_LAST_QUERY = "last_query_digits"
        private const val CACHE_KEY_LAST_QUERY_SAVED_AT = "last_query_saved_at"
        private const val QUERY_PERSISTENCE_WINDOW_MILLIS = 60_000L
        private const val TOP_USED_APP_COUNT = 12
        private const val TOP_USED_CONTACT_COUNT = 12
        private const val USAGE_LOOKBACK_MILLIS = 6L * 60L * 60L * 1000L

        const val ACTION_FORCE_REFRESH_INDEX = "com.cfx.quickdial.action.FORCE_REFRESH_INDEX"
        const val ACTION_APPLY_THEME = "com.cfx.quickdial.action.APPLY_THEME"

        @Volatile
        var isOverlayVisible: Boolean = false
    }

    private var windowManager: WindowManager? = null
    private var floatingView: View? = null
    private var popupCard: View? = null
    private var appsRow: LinearLayout? = null
    private var appsScroller: HorizontalScrollView? = null
    private var pageIndicator: LinearLayout? = null
    private var indicatorDash1: View? = null
    private var indicatorDash2: View? = null
    private var contactMenuCard: CardView? = null
    private var isClosing = false
    private var refreshToast: Toast? = null

    private val allApps = mutableListOf<LaunchableApp>()
    private val allContacts = mutableListOf<ContactEntry>()
    private val topUsedPackages = linkedSetOf<String>()
    private val iconCache = mutableMapOf<String, Drawable>()
    private val contactIconCache = mutableMapOf<String, Drawable>()
    private val queryDigits = StringBuilder()
    private val mainHandler = Handler(Looper.getMainLooper())
    private var keyPrimaryColor = 0
    private var keySecondaryColor = 0
    private var appLabelColor = 0
    private var numberLabelColor = 0
    private var overlayTextScale = 1f

    private val motionInterpolator = PathInterpolator(0.36f, 0f, 1f, 1f)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_FORCE_REFRESH_INDEX -> {
                rebuildIndexFromSystem()
                return START_NOT_STICKY
            }
            ACTION_APPLY_THEME -> {
                applyPopupTheme()
                refreshResults()
                return START_NOT_STICKY
            }
        }

        if (floatingView == null) {
            showOverlay()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        isOverlayVisible = false
        removeOverlay()
    }

    private fun showOverlay() {
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        floatingView = LayoutInflater.from(this).inflate(R.layout.overlay_dialer, null)
        popupCard = floatingView?.findViewById(R.id.popupCard)
        popupCard?.visibility = View.INVISIBLE
        appsRow = floatingView?.findViewById(R.id.appsRow)
        appsScroller = floatingView?.findViewById(R.id.appsScroller)
        pageIndicator = floatingView?.findViewById(R.id.pageIndicator)
        indicatorDash1 = floatingView?.findViewById(R.id.indicatorDash1)
        indicatorDash2 = floatingView?.findViewById(R.id.indicatorDash2)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        )

        floatingView?.findViewById<FrameLayout>(R.id.overlayRoot)?.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                if (contactMenuCard != null) {
                    if (isTouchOutsideContactMenu(event)) {
                        hideContactContextMenu()
                        return@setOnTouchListener true
                    }
                    return@setOnTouchListener false
                }
                if (isTouchOutsidePopup(event)) {
                    dismissWithAnimation()
                    return@setOnTouchListener true
                }
            }
            false
        }
        popupCard?.setOnClickListener {
            // Consume clicks so only outside taps dismiss the popup.
        }

        setupDialerKeys()
        setupPageIndicatorListener()
        restorePersistedQuery()
        topUsedPackages.clear()
        topUsedPackages.addAll(readCachedTopUsedPackages())

        windowManager?.addView(floatingView, params)
        isOverlayVisible = true
        applyPopupTheme()
        popupCard?.post { playOpenAnimation() }
        loadAppsFromCacheOrRefresh()
        mainHandler.postDelayed({
            loadContactsFromSystem()
            refreshTopUsedPackages()
        }, 140L)
    }

    private fun setupDialerKeys() {
        val keyMap = mapOf(
            R.id.key2 to "2",
            R.id.key3 to "3",
            R.id.key4 to "4",
            R.id.key5 to "5",
            R.id.key6 to "6",
            R.id.key7 to "7",
            R.id.key8 to "8",
            R.id.key9 to "9"
        )

        keyMap.forEach { (id, digit) ->
            floatingView?.findViewById<TextView>(id)?.setOnClickListener { view ->
                if (dismissContextMenuIfOpen(view)) return@setOnClickListener
                performConfiguredHaptic(view)
                queryDigits.append(digit)
                persistQuery()
                refreshResults()
            }
        }

        floatingView?.findViewById<View>(R.id.keyClearContainer)?.setOnClickListener { view ->
            if (dismissContextMenuIfOpen(view)) return@setOnClickListener
            performConfiguredHaptic(view)
            queryDigits.clear()
            clearPersistedQuery()
            refreshResults()
        }
        floatingView?.findViewById<View>(R.id.keyClearContainer)?.setOnLongClickListener { view ->
            if (dismissContextMenuIfOpen(view, isLongPress = true)) return@setOnLongClickListener true
            performConfiguredHaptic(view, isLongPress = true)
            openSettings()
            true
        }
        floatingView?.findViewById<View>(R.id.keyClearContainer)?.setOnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> view.parent?.requestDisallowInterceptTouchEvent(true)
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> view.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }

        styleT9Key(R.id.key2, "12", "ABC")
        styleT9Key(R.id.key3, "3", "DEF")
        styleT9Key(R.id.key4, "4", "GHI")
        styleT9Key(R.id.key5, "5", "JKL")
        styleT9Key(R.id.key6, "6", "MNO")
        styleT9Key(R.id.key7, "7", "PQRS")
        styleT9Key(R.id.key8, "8", "TUV")
        styleT9Key(R.id.key9, "90", "WXYZ")
    }

    private fun performConfiguredHaptic(view: View, isLongPress: Boolean = false) {
        if (!AppSettings.isHapticFeedbackEnabled(this)) return
        val feedbackConstant = if (isLongPress) {
            HapticFeedbackConstants.LONG_PRESS
        } else {
            HapticFeedbackConstants.VIRTUAL_KEY
        }
        view.performHapticFeedback(feedbackConstant)
    }
    private fun styleT9Key(id: Int, digit: String, letters: String) {
        val keyView = floatingView?.findViewById<TextView>(id) ?: return
        val display = "$digit\n$letters"
        val styled = SpannableString(display)
        val digitsEnd = digit.length

        keyView.setTextSize(TypedValue.COMPLEX_UNIT_SP, scaledOverlaySp(18f))
        keyView.includeFontPadding = false

        styled.setSpan(
            ForegroundColorSpan(keyPrimaryColor),
            0,
            digitsEnd,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        styled.setSpan(
            StyleSpan(Typeface.BOLD),
            0,
            digitsEnd,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        styled.setSpan(
            ForegroundColorSpan(keySecondaryColor),
            digitsEnd + 1,
            display.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        keyView.text = styled
    }

    private fun applyPopupTheme() {
        val darkMode = AppSettings.isDarkMode(this)
        val popupBackground = if (darkMode) 0xFF121212.toInt() else 0xFFF0F3F8.toInt()
        keyPrimaryColor = if (darkMode) getColor(R.color.key_primary) else getColor(R.color.key_primary_light)
        keySecondaryColor = if (darkMode) 0xFFF4F4F4.toInt() else 0xFF1E2430.toInt()
        appLabelColor = if (darkMode) getColor(R.color.app_label) else 0xFF1B2430.toInt()
        numberLabelColor = if (darkMode) 0xFF9EA5B0.toInt() else 0xFF6B7482.toInt()
        overlayTextScale = (1f / resources.configuration.fontScale).coerceIn(0.58f, 1f)

        (popupCard as? CardView)?.setCardBackgroundColor(popupBackground)
        floatingView?.findViewById<TextView>(R.id.keyClear)?.apply {
            setTextColor(keyPrimaryColor)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, scaledOverlaySp(22f))
            includeFontPadding = false
            maxLines = 2
        }
        styleT9Key(R.id.key2, "12", "ABC")
        styleT9Key(R.id.key3, "3", "DEF")
        styleT9Key(R.id.key4, "4", "GHI")
        styleT9Key(R.id.key5, "5", "JKL")
        styleT9Key(R.id.key6, "6", "MNO")
        styleT9Key(R.id.key7, "7", "PQRS")
        styleT9Key(R.id.key8, "8", "TUV")
        styleT9Key(R.id.key9, "90", "WXYZ")
        updatePageIndicator(onSecondPage = false)
    }

    private fun openSettings() {
        val intent = Intent(this, SettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        hideContactContextMenu()
        floatingView?.visibility = View.GONE
        popupCard?.visibility = View.GONE
        removeOverlayImmediate()
        startActivity(intent)
        stopSelf()
    }

    private fun setupPageIndicatorListener() {
        appsScroller?.setOnScrollChangeListener { _, scrollX, _, _, _ ->
            val maxScroll = (appsScroller?.getChildAt(0)?.width ?: 0) - (appsScroller?.width ?: 0)
            if (maxScroll > 0) {
                val onSecondPage = scrollX > maxScroll / 2
                updatePageIndicator(onSecondPage)
            }
        }
    }

    private fun loadAppsFromCacheOrRefresh() {
        val cached = readCachedApps()
        if (cached.isNotEmpty()) {
            allApps.clear()
            allApps.addAll(cached)
            refreshResults()
            return
        }
        rebuildIndexFromSystem()
    }

    private fun rebuildIndexFromSystem() {
        Thread {
            val indexedApps = queryLaunchableAppsFromSystem()
            val indexedContacts = queryContactsFromSystem()
            val mostUsedPackages = queryTopUsedPackagesFromSystem(indexedApps)
            saveCachedApps(indexedApps)
            if (mostUsedPackages.isNotEmpty()) {
                saveCachedTopUsedPackages(mostUsedPackages)
            }

            mainHandler.post {
                allApps.clear()
                allApps.addAll(indexedApps)
                allContacts.clear()
                allContacts.addAll(indexedContacts)
                topUsedPackages.clear()
                if (mostUsedPackages.isNotEmpty()) {
                    topUsedPackages.addAll(mostUsedPackages)
                } else {
                    topUsedPackages.addAll(readCachedTopUsedPackages())
                }
                iconCache.clear()
                contactIconCache.clear()
                refreshResults()
                showRefreshToast()
            }
        }.start()
    }

    private fun loadContactsFromSystem() {
        Thread {
            val contacts = queryContactsFromSystem()
            mainHandler.post {
                allContacts.clear()
                allContacts.addAll(contacts)
                refreshResults()
            }
        }.start()
    }

    private fun refreshTopUsedPackages() {
        Thread {
            val mostUsedPackages = queryTopUsedPackagesFromSystem(allApps)
            if (mostUsedPackages.isNotEmpty()) {
                saveCachedTopUsedPackages(mostUsedPackages)
            }

            mainHandler.post {
                if (mostUsedPackages.isNotEmpty()) {
                    topUsedPackages.clear()
                    topUsedPackages.addAll(mostUsedPackages)
                    refreshResults()
                }
            }
        }.start()
    }

    private fun showRefreshToast() {
        refreshToast?.cancel()
        val toast = Toast.makeText(this, "App index refreshed", Toast.LENGTH_SHORT)
        val yOffset = resources.getDimensionPixelSize(R.dimen.popup_bottom_margin) +
            resources.getDimensionPixelSize(R.dimen.popup_width) + 24
        toast.setGravity(Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL, 0, yOffset)
        toast.show()
        refreshToast = toast
        mainHandler.postDelayed({ refreshToast?.cancel() }, 500L)
    }

    private fun queryLaunchableAppsFromSystem(): List<LaunchableApp> {
        val pm = packageManager
        val intent = Intent(Intent.ACTION_MAIN, null).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
        }

        val resolvedApps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            pm.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)
        }

        return resolvedApps
            .filter { info -> info.activityInfo?.packageName != packageName }
            .sortedWith(
                compareBy(
                    { info ->
                        val flags = info.activityInfo.applicationInfo.flags
                        (flags and ApplicationInfo.FLAG_SYSTEM) != 0
                    },
                    { info -> info.loadLabel(pm).toString().lowercase() }
                )
            )
            .distinctBy { info -> "${info.activityInfo.packageName}/${info.activityInfo.name}" }
            .map { info ->
                val label = info.loadLabel(pm).toString()
                LaunchableApp(
                    label = label,
                    packageName = info.activityInfo.packageName,
                    activityName = info.activityInfo.name,
                    t9Signature = toT9Signature(label)
                )
            }
    }

    private fun queryTopUsedPackagesFromSystem(apps: List<LaunchableApp>): List<String> {
        if (apps.isEmpty() || !hasUsageStatsPermission()) {
            return emptyList()
        }

        val usageStatsManager = getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            ?: return emptyList()

        val endTime = System.currentTimeMillis()
        val startTime = endTime - USAGE_LOOKBACK_MILLIS
        val launchablePackages = apps.mapTo(mutableSetOf()) { it.packageName }

        val usageStats = try {
            usageStatsManager.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, startTime, endTime)
        } catch (_: Exception) {
            emptyList()
        }
        if (usageStats.isNullOrEmpty()) {
            return emptyList()
        }

        data class UsageAggregate(var foregroundMs: Long = 0L, var lastUsedMs: Long = 0L)
        val usageByPackage = mutableMapOf<String, UsageAggregate>()
        usageStats.forEach { stat ->
            val pkg = stat.packageName ?: return@forEach
            if (pkg == packageName || pkg !in launchablePackages) return@forEach

            val aggregate = usageByPackage.getOrPut(pkg) { UsageAggregate() }
            aggregate.foregroundMs += stat.totalTimeInForeground
            if (stat.lastTimeUsed > aggregate.lastUsedMs) {
                aggregate.lastUsedMs = stat.lastTimeUsed
            }
        }

        return usageByPackage.entries
            .sortedWith(
                compareByDescending<Map.Entry<String, UsageAggregate>> { it.value.foregroundMs }
                    .thenByDescending { it.value.lastUsedMs }
            )
            .take(TOP_USED_APP_COUNT)
            .map { it.key }
    }

    private fun queryContactsFromSystem(): List<ContactEntry> {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) {
            return emptyList()
        }

        val projection = arrayOf(
            ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
            ContactsContract.CommonDataKinds.Phone.NUMBER,
            ContactsContract.CommonDataKinds.Phone.PHOTO_URI,
            ContactsContract.CommonDataKinds.Phone.CONTACT_ID,
            ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY,
            ContactsContract.CommonDataKinds.Phone.STARRED,
            ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED,
            ContactsContract.CommonDataKinds.Phone.LAST_TIME_CONTACTED
        )

        val deduped = linkedMapOf<String, ContactEntry>()
        contentResolver.query(
            ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
            projection,
            null,
            null,
            null
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME)
            val numberIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.NUMBER)
            val photoIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.PHOTO_URI)
            val contactIdIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.CONTACT_ID)
            val lookupKeyIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LOOKUP_KEY)
            val starredIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.STARRED)
            val timesIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.TIMES_CONTACTED)
            val lastTimeIdx = cursor.getColumnIndex(ContactsContract.CommonDataKinds.Phone.LAST_TIME_CONTACTED)
            if (nameIdx == -1 || numberIdx == -1) return@use

            while (cursor.moveToNext()) {
                val name = cursor.getString(nameIdx)?.trim().orEmpty()
                val number = cursor.getString(numberIdx)?.trim().orEmpty()
                val photoUri = if (photoIdx != -1) cursor.getString(photoIdx) else null
                val contactId = if (contactIdIdx != -1) cursor.getLong(contactIdIdx) else -1L
                val lookupKey = if (lookupKeyIdx != -1) cursor.getString(lookupKeyIdx) else null
                val starred = starredIdx != -1 && cursor.getInt(starredIdx) > 0
                val timesContacted = if (timesIdx != -1) cursor.getInt(timesIdx) else 0
                val lastTimeContacted = if (lastTimeIdx != -1) cursor.getLong(lastTimeIdx) else 0L
                if (name.isBlank() || number.isBlank()) continue

                val normalizedNumber = normalizePhoneForDedup(number)
                val key = "${name.lowercase()}|$normalizedNumber"
                val candidate = ContactEntry(
                    name = name,
                    phoneNumber = number,
                    photoUri = photoUri,
                    contactId = contactId,
                    lookupKey = lookupKey,
                    t9Signature = toT9Signature(name),
                    starred = starred,
                    timesContacted = timesContacted,
                    lastTimeContacted = lastTimeContacted
                )

                val existing = deduped[key]
                if (existing == null || isBetterContactCandidate(candidate, existing)) {
                    deduped[key] = candidate
                }
            }
        }

        return deduped.values.sortedWith(
            compareByDescending<ContactEntry> { it.starred }
                .thenByDescending { it.timesContacted }
                .thenByDescending { it.lastTimeContacted }
                .thenBy { it.name.lowercase() }
        )
    }

    private fun normalizePhoneForDedup(raw: String): String {
        val digits = raw.filter { it.isDigit() }
        if (digits.isEmpty()) return raw.lowercase().trim()

        // India-focused normalization for dedup:
        // treat +91XXXXXXXXXX and XXXXXXXXXX as the same number.
        var normalized = digits
        if (normalized.length > 10 && normalized.startsWith("91")) {
            normalized = normalized.removePrefix("91")
        }
        if (normalized.length > 10) {
            normalized = normalized.takeLast(10)
        }
        return normalized
    }

    private fun isBetterContactCandidate(candidate: ContactEntry, existing: ContactEntry): Boolean {
        if (candidate.photoUri != null && existing.photoUri == null) return true
        if (candidate.starred != existing.starred) return candidate.starred
        if (candidate.timesContacted != existing.timesContacted) {
            return candidate.timesContacted > existing.timesContacted
        }
        if (candidate.lastTimeContacted != existing.lastTimeContacted) {
            return candidate.lastTimeContacted > existing.lastTimeContacted
        }
        return false
    }

    private fun readCachedApps(): List<LaunchableApp> {
        val prefs = getSharedPreferences(CACHE_PREF, MODE_PRIVATE)
        val json = prefs.getString(CACHE_KEY, null) ?: return emptyList()
        return try {
            val array = JSONArray(json)
            buildList {
                for (i in 0 until array.length()) {
                    val item = array.optJSONObject(i) ?: continue
                    val label = item.optString("label")
                    val packageName = item.optString("packageName")
                    val activityName = item.optString("activityName")
                    val signature = item.optString("t9Signature")
                    if (label.isNotBlank() && packageName.isNotBlank() && activityName.isNotBlank()) {
                        add(
                            LaunchableApp(
                                label = label,
                                packageName = packageName,
                                activityName = activityName,
                                t9Signature = signature.ifBlank { toT9Signature(label) }
                            )
                        )
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun readCachedTopUsedPackages(): List<String> {
        val prefs = getSharedPreferences(CACHE_PREF, MODE_PRIVATE)
        val json = prefs.getString(CACHE_KEY_TOP_USED_PACKAGES, null) ?: return emptyList()
        return try {
            val array = JSONArray(json)
            buildList {
                for (i in 0 until array.length()) {
                    val packageName = array.optString(i)
                    if (packageName.isNotBlank()) {
                        add(packageName)
                    }
                }
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun saveCachedApps(apps: List<LaunchableApp>) {
        val array = JSONArray()
        apps.forEach { app ->
            val item = JSONObject()
            item.put("label", app.label)
            item.put("packageName", app.packageName)
            item.put("activityName", app.activityName)
            item.put("t9Signature", app.t9Signature)
            array.put(item)
        }
        getSharedPreferences(CACHE_PREF, MODE_PRIVATE)
            .edit()
            .putString(CACHE_KEY, array.toString())
            .apply()
    }

    private fun saveCachedTopUsedPackages(packages: List<String>) {
        val array = JSONArray()
        packages.forEach(array::put)
        getSharedPreferences(CACHE_PREF, MODE_PRIVATE)
            .edit()
            .putString(CACHE_KEY_TOP_USED_PACKAGES, array.toString())
            .apply()
    }

    private fun restorePersistedQuery() {
        val prefs = getSharedPreferences(CACHE_PREF, MODE_PRIVATE)
        val savedAt = prefs.getLong(CACHE_KEY_LAST_QUERY_SAVED_AT, 0L)
        val isFresh = savedAt > 0L && System.currentTimeMillis() - savedAt <= QUERY_PERSISTENCE_WINDOW_MILLIS
        val cached = if (isFresh) {
            prefs.getString(CACHE_KEY_LAST_QUERY, "")
                .orEmpty()
                .filter { it.isDigit() }
        } else {
            clearPersistedQuery()
            ""
        }
        queryDigits.clear()
        queryDigits.append(cached)
    }

    private fun persistQuery() {
        getSharedPreferences(CACHE_PREF, MODE_PRIVATE)
            .edit()
            .putString(CACHE_KEY_LAST_QUERY, queryDigits.toString())
            .putLong(CACHE_KEY_LAST_QUERY_SAVED_AT, System.currentTimeMillis())
            .apply()
    }

    private fun clearPersistedQuery() {
        getSharedPreferences(CACHE_PREF, MODE_PRIVATE)
            .edit()
            .remove(CACHE_KEY_LAST_QUERY)
            .remove(CACHE_KEY_LAST_QUERY_SAVED_AT)
            .apply()
    }

    private fun hasUsageStatsPermission(): Boolean {
        val appOpsManager = getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            appOpsManager.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(),
                packageName
            )
        } else {
            @Suppress("DEPRECATION")
            appOpsManager.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(),
                packageName
            )
        }
        return mode == AppOpsManager.MODE_ALLOWED
    }

    private fun refreshResults() {
        val query = queryDigits.toString()
        val searchAppsEnabled = AppSettings.isSearchAppsEnabled(this)
        val searchContactsEnabled = AppSettings.isSearchContactsEnabled(this)

        val appItems = if (searchAppsEnabled) {
            allApps.map { SearchItem(label = it.label, t9Signature = it.t9Signature, app = it) }
        } else {
            emptyList()
        }
        val contactItems = if (searchContactsEnabled) {
            allContacts.map { SearchItem(label = it.name, t9Signature = it.t9Signature, contact = it) }
        } else {
            emptyList()
        }

        val tierOneAppItems = appItems.filter { item ->
            item.app?.packageName in topUsedPackages
        }
        val remainingAppItems = appItems.filter { item ->
            item.app?.packageName !in topUsedPackages
        }
        val topContactItems = contactItems.take(TOP_USED_CONTACT_COUNT)
        val remainingContactItems = contactItems.drop(TOP_USED_CONTACT_COUNT)

        val filtered = if (query.isEmpty()) {
            (tierOneAppItems + topContactItems + remainingAppItems + remainingContactItems).take(6)
        } else {
            val topAppStarts = tierOneAppItems.filter { it.t9Signature.startsWith(query) }
            val topAppContains = tierOneAppItems.filter {
                !it.t9Signature.startsWith(query) && it.t9Signature.contains(query)
            }
            val topContactStarts = topContactItems.filter { contactStartsWithQuery(it, query) }
            val topContactContains = topContactItems.filter {
                !contactStartsWithQuery(it, query) && contactContainsQuery(it, query)
            }
            val remainingAppStarts = remainingAppItems.filter { it.t9Signature.startsWith(query) }
            val remainingAppContains = remainingAppItems.filter {
                !it.t9Signature.startsWith(query) && it.t9Signature.contains(query)
            }
            val remainingContactStarts = remainingContactItems.filter { contactStartsWithQuery(it, query) }
            val remainingContactContains = remainingContactItems.filter {
                !contactStartsWithQuery(it, query) && contactContainsQuery(it, query)
            }

            (
                topAppStarts +
                    topContactStarts +
                    remainingAppStarts +
                    remainingContactStarts +
                    topAppContains +
                    topContactContains +
                    remainingAppContains +
                    remainingContactContains
                ).take(6)
        }

        renderItems(filtered)
    }

    private fun contactStartsWithQuery(item: SearchItem, query: String): Boolean {
        if (query.isEmpty()) return false
        if (item.t9Signature.startsWith(query)) return true

        val contact = item.contact ?: return false
        return buildPhoneSearchVariants(contact.phoneNumber).any { number ->
            matchesAt(number, query, startIndex = 0)
        }
    }

    private fun contactContainsQuery(item: SearchItem, query: String): Boolean {
        if (query.isEmpty()) return false
        if (item.t9Signature.contains(query)) return true

        val contact = item.contact ?: return false
        return buildPhoneSearchVariants(contact.phoneNumber).any { number ->
            containsWithKeyAliases(number, query)
        }
    }

    private fun buildPhoneSearchVariants(raw: String): List<String> {
        val digits = raw.filter { it.isDigit() }
        if (digits.isEmpty()) return emptyList()

        val variants = linkedSetOf(digits)

        // India-friendly handling:
        // +91XXXXXXXXXX can also be searched using 0XXXXXXXXXX.
        var local = digits
        if (local.length > 10 && local.startsWith("91")) {
            local = local.removePrefix("91")
        }
        if (local.length > 10) {
            local = local.takeLast(10)
        }
        if (local.length == 10) {
            variants.add(local)
            variants.add("0$local")
        }

        return variants.toList()
    }

    private fun containsWithKeyAliases(target: String, query: String): Boolean {
        if (query.length > target.length) return false
        val maxStart = target.length - query.length
        for (start in 0..maxStart) {
            if (matchesAt(target, query, start)) {
                return true
            }
        }
        return false
    }

    private fun matchesAt(target: String, query: String, startIndex: Int): Boolean {
        if (startIndex < 0 || startIndex + query.length > target.length) return false
        for (i in query.indices) {
            if (!isDigitMatch(query[i], target[startIndex + i])) {
                return false
            }
        }
        return true
    }

    private fun isDigitMatch(queryDigit: Char, targetDigit: Char): Boolean {
        if (queryDigit == targetDigit) return true
        return when (queryDigit) {
            // Key "12": query '2' can represent either 1 or 2.
            '2' -> targetDigit == '1' || targetDigit == '2'
            // Key "90": query '9' can represent either 9 or 0.
            '9' -> targetDigit == '9' || targetDigit == '0'
            else -> false
        }
    }

    private fun renderItems(items: List<SearchItem>) {
        val row = appsRow ?: return
        row.removeAllViews()

        val itemWidth = resources.getDimensionPixelSize(R.dimen.app_item_width)
        val iconSize = resources.getDimensionPixelSize(R.dimen.app_icon_size)

        if (items.isEmpty()) {
            row.addView(TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
                gravity = Gravity.CENTER
                text = "No Results"
                setTextColor(keyPrimaryColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, scaledOverlaySp(20f))
                setTypeface(typeface, Typeface.BOLD)
                includeFontPadding = false
            })
            pageIndicator?.visibility = View.INVISIBLE
            updatePageIndicator(onSecondPage = false)
            appsScroller?.post { appsScroller?.scrollTo(0, 0) }
            return
        }

        items.forEach { item ->
            val card = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = android.view.Gravity.CENTER_HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(itemWidth, ViewGroup.LayoutParams.WRAP_CONTENT)
                setOnClickListener { view ->
                    if (dismissContextMenuIfOpen(view)) return@setOnClickListener
                    performConfiguredHaptic(view)
                    when {
                        item.app != null -> launchApp(item.app)
                        item.contact != null -> showContextMenu(view, item)
                    }
                }
                setOnLongClickListener { view ->
                    if (dismissContextMenuIfOpen(view, isLongPress = true)) return@setOnLongClickListener true
                    performConfiguredHaptic(view, isLongPress = true)
                    showContextMenu(view, item)
                    true
                }
            }

            val iconView = ImageView(this).apply {
                layoutParams = LinearLayout.LayoutParams(iconSize, iconSize)
                scaleType = ImageView.ScaleType.FIT_CENTER
                adjustViewBounds = true
                val hasContactPhoto = item.contact?.photoUri != null
                if (hasContactPhoto) {
                    setBackgroundResource(R.drawable.contact_photo_round_clip)
                    clipToOutline = true
                    scaleType = ImageView.ScaleType.CENTER_CROP
                }
                setImageDrawable(
                    if (item.app != null) {
                        resolveIcon(item.app)
                    } else {
                        resolveContactIcon(item.contact!!)
                    }
                )
            }

            val labelView = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                text = buildHighlightedLabel(item)
                setTextColor(appLabelColor)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, scaledOverlaySp(13f))
                includeFontPadding = false
                maxWidth = itemWidth - dp(18)
                gravity = Gravity.CENTER
            }

            val labelContainer: View = if (item.contact != null) {
                LinearLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = 10
                    }
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL

                    addView(ImageView(this@FloatingDialerService).apply {
                        layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                            rightMargin = dp(4)
                        }
                        setImageResource(R.drawable.mobile)
                        scaleType = ImageView.ScaleType.FIT_CENTER
                    })
                    addView(labelView)
                }
            } else {
                labelView.apply {
                    layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                        topMargin = 10
                    }
                }
            }

            card.addView(iconView)
            card.addView(labelContainer)
            row.addView(card)
        }

        val hasSecondPage = items.size > 3
        pageIndicator?.visibility = if (hasSecondPage) View.VISIBLE else View.INVISIBLE
        updatePageIndicator(onSecondPage = false)
        appsScroller?.post { appsScroller?.scrollTo(0, 0) }
    }

    private fun buildHighlightedLabel(item: SearchItem): CharSequence {
        val query = queryDigits.toString()
        if (query.isBlank()) return item.label

        val range = findHighlightRange(item.label, query) ?: return item.label
        return SpannableString(item.label).apply {
            setSpan(
                BackgroundColorSpan(Color.argb(140, 103, 76, 28)),
                range.first,
                range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            setSpan(
                ForegroundColorSpan(Color.WHITE),
                range.first,
                range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
            setSpan(
                StyleSpan(Typeface.BOLD),
                range.first,
                range.last + 1,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
    }

    private fun findHighlightRange(label: String, query: String): IntRange? {
        val signature = StringBuilder()
        val originalIndexes = mutableListOf<Int>()
        label.forEachIndexed { index, char ->
            if (char.isLetterOrDigit()) {
                signature.append(toT9Signature(char.toString()))
                originalIndexes.add(index)
            }
        }
        if (query.length > signature.length) return null
        val start = findMatchStart(signature.toString(), query) ?: return null
        val end = start + query.length - 1
        return originalIndexes[start]..originalIndexes[end]
    }

    private fun findMatchStart(target: String, query: String): Int? {
        if (query.isBlank() || query.length > target.length) return null
        val maxStart = target.length - query.length
        for (start in 0..maxStart) {
            if (matchesAt(target, query, start)) {
                return start
            }
        }
        return null
    }
    private fun updatePageIndicator(onSecondPage: Boolean) {
        val activeColor = keyPrimaryColor
        val inactiveColor = Color.argb(
            (255 * 0.35f).toInt(),
            Color.red(activeColor),
            Color.green(activeColor),
            Color.blue(activeColor)
        )
        indicatorDash1?.background = createDashDrawable(if (onSecondPage) inactiveColor else activeColor)
        indicatorDash2?.background = createDashDrawable(if (onSecondPage) activeColor else inactiveColor)
    }

    private fun createDashDrawable(color: Int): Drawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = 2f * resources.displayMetrics.density
            setColor(color)
        }
    }

    private fun resolveIcon(app: LaunchableApp): Drawable {
        val key = "${app.packageName}/${app.activityName}"
        iconCache[key]?.let { return it }

        val icon = try {
            packageManager.getActivityIcon(ComponentName(app.packageName, app.activityName))
        } catch (_: Exception) {
            try {
                packageManager.getApplicationIcon(app.packageName)
            } catch (_: Exception) {
                getDrawable(android.R.drawable.sym_def_app_icon)!!
            }
        }
        iconCache[key] = icon
        return icon
    }

    private fun resolveContactIcon(contact: ContactEntry): Drawable {
        val key = "${contact.name}|${contact.phoneNumber}"
        contactIconCache[key]?.let { return it }

        val icon = contact.photoUri?.let { uriText ->
            try {
                contentResolver.openInputStream(Uri.parse(uriText))?.use { stream ->
                    BitmapDrawable(resources, BitmapFactory.decodeStream(stream))
                }
            } catch (_: Exception) {
                null
            }
        } ?: getDrawable(R.drawable.contact_fallback)!!

        contactIconCache[key] = icon
        return icon
    }

    private fun launchApp(app: LaunchableApp) {
        val launchIntent = Intent(Intent.ACTION_MAIN).apply {
            setClassName(app.packageName, app.activityName)
            addCategory(Intent.CATEGORY_LAUNCHER)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(launchIntent)
        dismissWithAnimation()
    }

    private fun callContact(contact: ContactEntry) {
        val uri = Uri.parse("tel:${Uri.encode(contact.phoneNumber)}")
        val intent = Intent(Intent.ACTION_DIAL, uri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        hideContactContextMenu()
        dismissWithAnimation {
            startActivity(intent)
        }
    }

    private fun showContextMenu(anchor: View, item: SearchItem) {
        try {
            hideContactContextMenu()
            if (item.app != null) {
                showAppContextMenu(anchor, item.app)
            } else if (item.contact != null) {
                showContactContextMenu(anchor, item.contact)
            }
        } catch (_: Exception) {
            Toast.makeText(this, "Unable to open menu", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showAppContextMenu(anchor: View, app: LaunchableApp) {
        val root = floatingView?.findViewById<FrameLayout>(R.id.overlayRoot) ?: return
        hideContactContextMenu()
        val menuWidth = ((root.width * 0.42f).toInt()).coerceIn(dp(170), dp(210))

        val card = CardView(this).apply {
            radius = 14f * resources.displayMetrics.density
            cardElevation = 18f * resources.displayMetrics.density
            setCardBackgroundColor(0xFF2A2D33.toInt())
            layoutParams = createAnchoredMenuLayoutParams(
                anchor = anchor,
                menuWidth = menuWidth,
                estimatedHeight = dp(220),
                alignTopLeftToAnchor = true,
                alignXFraction = 0.56f,
                alignYFraction = 0.66f
            )
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(10))
        }

        val titleView = TextView(this).apply {
            text = app.label
            setTextColor(keyPrimaryColor)
            textSize = 18f
            setTypeface(typeface, Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        }
        container.addView(titleView)

        container.addView(
            createSingleActionRow("App info", R.drawable.information) {
                hideContactContextMenu()
                openAppInfo(app)
            }
        )
        container.addView(
            createSingleActionRow("PlayStore", R.drawable.playstore) {
                hideContactContextMenu()
                openPlayStorePage(app)
            }
        )

        card.addView(container)
        root.addView(card)
        contactMenuCard = card
    }

    private fun showContactContextMenu(anchor: View, contact: ContactEntry) {
        val root = floatingView?.findViewById<FrameLayout>(R.id.overlayRoot) ?: return
        hideContactContextMenu()
        val menuWidth = ((root.width * 0.52f).toInt()).coerceIn(dp(200), dp(245))
        val estimatedHeight = dp(230)

        val card = CardView(this).apply {
            radius = 14f * resources.displayMetrics.density
            cardElevation = 18f * resources.displayMetrics.density
            setCardBackgroundColor(0xFF2A2D33.toInt())
            layoutParams = createAnchoredMenuLayoutParams(
                anchor = anchor,
                menuWidth = menuWidth,
                estimatedHeight = estimatedHeight,
                forceBelow = true,
                alignTopLeftToAnchor = true,
                alignXFraction = 0.56f,
                alignYFraction = 0.66f
            )
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }

        container.addView(
            createTwoActionRow(
                leftLabel = "Call",
                rightLabel = "SMS",
                leftIconRes = R.drawable.phone,
                rightIconRes = R.drawable.message,
                onLeft = {
                    hideContactContextMenu()
                    callContact(contact)
                },
                onRight = {
                    hideContactContextMenu()
                    messageContact(contact)
                }
            )
        )
        container.addView(
            createTwoActionRow(
                leftLabel = "Chat",
                rightLabel = "Call",
                leftIconRes = R.drawable.whatsapp,
                rightIconRes = R.drawable.whatsapp,
                onLeft = {
                    hideContactContextMenu()
                    openWhatsAppMessage(contact)
                },
                onRight = {
                    hideContactContextMenu()
                    openWhatsAppCall(contact)
                }
            )
        )
        container.addView(
            createTwoActionRow(
                leftLabel = "Edit",
                rightLabel = "Info",
                leftIconRes = R.drawable.pencil,
                rightIconRes = R.drawable.information,
                onLeft = {
                    hideContactContextMenu()
                    editContact(contact)
                },
                onRight = {
                    hideContactContextMenu()
                    openContactInfo(contact)
                }
            )
        )

        card.addView(container)
        root.addView(card)
        contactMenuCard = card
    }

    private fun createAnchoredMenuLayoutParams(
        anchor: View,
        menuWidth: Int,
        estimatedHeight: Int,
        forceBelow: Boolean = false,
        alignTopLeftToAnchor: Boolean = false,
        alignXFraction: Float = 0f,
        alignYFraction: Float = 0f
    ): FrameLayout.LayoutParams {
        val root = floatingView?.findViewById<FrameLayout>(R.id.overlayRoot)
        val rootWidth = root?.width?.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val rootHeight = root?.height?.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels

        val rootLoc = IntArray(2)
        val anchorLoc = IntArray(2)
        root?.getLocationOnScreen(rootLoc)
        anchor.getLocationOnScreen(anchorLoc)

        val anchorX = anchorLoc[0] - rootLoc[0]
        val anchorY = anchorLoc[1] - rootLoc[1]
        val horizontalPadding = dp(10)
        val verticalGap = dp(8)

        val left: Int
        val top: Int
        if (alignTopLeftToAnchor) {
            val targetLeft = anchorX + (anchor.width * alignXFraction).toInt()
            val targetTop = anchorY + (anchor.height * alignYFraction).toInt()
            left = targetLeft.coerceIn(horizontalPadding, (rootWidth - menuWidth - horizontalPadding).coerceAtLeast(horizontalPadding))
            top = targetTop.coerceIn(horizontalPadding, (rootHeight - estimatedHeight - horizontalPadding).coerceAtLeast(horizontalPadding))
        } else {
            val anchorCenterX = anchorX + (anchor.width / 2)
            var dynamicLeft = anchorCenterX - (menuWidth / 2)
            dynamicLeft = dynamicLeft.coerceIn(
                horizontalPadding,
                (rootWidth - menuWidth - horizontalPadding).coerceAtLeast(horizontalPadding)
            )

            var dynamicTop = anchorY + anchor.height + verticalGap
            if (!forceBelow && dynamicTop + estimatedHeight > rootHeight - horizontalPadding) {
                dynamicTop = anchorY - estimatedHeight - verticalGap
            } else if (forceBelow) {
                dynamicTop = dynamicTop.coerceAtMost((rootHeight - estimatedHeight - horizontalPadding).coerceAtLeast(horizontalPadding))
            }
            left = dynamicLeft
            top = dynamicTop.coerceIn(horizontalPadding, (rootHeight - horizontalPadding).coerceAtLeast(horizontalPadding))
        }

        return FrameLayout.LayoutParams(menuWidth, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            gravity = Gravity.TOP or Gravity.START
            leftMargin = left
            topMargin = top
        }
    }

    private fun uninstallApp(app: LaunchableApp) {
        if (!canUninstallApp(app.packageName)) {
            Toast.makeText(this, "This app cannot be uninstalled", Toast.LENGTH_SHORT).show()
            openAppInfo(app)
            return
        }
        val intent = Intent(Intent.ACTION_UNINSTALL_PACKAGE, Uri.parse("package:${app.packageName}")).apply {
            putExtra(Intent.EXTRA_RETURN_RESULT, true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!safelyStartActivity(intent)) {
            // Some ROMs block direct uninstall from overlays; fall back to app info.
            Toast.makeText(this, "Unable to open uninstall screen", Toast.LENGTH_SHORT).show()
            openAppInfo(app)
            return
        }
        dismissWithAnimation()
    }

    private fun openAppInfo(app: LaunchableApp) {
        val intent = Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${app.packageName}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        safelyStartActivity(intent)
        dismissWithAnimation()
    }

    private fun openPlayStorePage(app: LaunchableApp) {
        val marketIntent = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=${app.packageName}")).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!safelyStartActivity(marketIntent)) {
            val webIntent = Intent(
                Intent.ACTION_VIEW,
                Uri.parse("https://play.google.com/store/apps/details?id=${app.packageName}")
            ).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            safelyStartActivity(webIntent)
        }
        dismissWithAnimation()
    }

    private fun messageContact(contact: ContactEntry) {
        val intent = Intent(Intent.ACTION_SENDTO).apply {
            data = Uri.parse("smsto:${Uri.encode(contact.phoneNumber)}")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        safelyStartActivity(intent)
        dismissWithAnimation()
    }

    private fun canUseWhatsApp(contact: ContactEntry): Boolean {
        val pm = packageManager
        if (!isPackageInstalled("com.whatsapp")) return false
        val number = whatsappNumber(contact.phoneNumber) ?: return false
        val messageIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number")).apply {
            setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val callIntent = Intent(Intent.ACTION_VIEW, Uri.parse("whatsapp://call?phone=$number")).apply {
            setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val canMessage = messageIntent.resolveActivity(pm) != null
        val canCall = callIntent.resolveActivity(pm) != null
        return canMessage || canCall
    }

    private fun openWhatsAppMessage(contact: ContactEntry) {
        val number = whatsappNumber(contact.phoneNumber)
        if (number == null) {
            Toast.makeText(this, "Invalid number for WhatsApp", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number")).apply {
            setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!safelyStartActivity(intent)) {
            Toast.makeText(this, "WhatsApp not available for this number", Toast.LENGTH_SHORT).show()
        } else {
            dismissWithAnimation()
        }
    }

    private fun openWhatsAppCall(contact: ContactEntry) {
        val number = whatsappNumber(contact.phoneNumber)
        if (number == null) {
            Toast.makeText(this, "Invalid number for WhatsApp", Toast.LENGTH_SHORT).show()
            return
        }
        val messageIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://wa.me/$number")).apply {
            setPackage("com.whatsapp")
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        if (!safelyStartActivity(messageIntent)) {
            Toast.makeText(this, "WhatsApp not available for this number", Toast.LENGTH_SHORT).show()
        } else {
            dismissWithAnimation()
        }
    }

    private fun editContact(contact: ContactEntry) {
        val contactUri = buildContactUri(contact)
        if (contactUri == null) {
            Toast.makeText(this, "Contact info unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_EDIT).apply {
            setDataAndType(contactUri, ContactsContract.Contacts.CONTENT_ITEM_TYPE)
            putExtra("finishActivityOnSaveCompleted", true)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        safelyStartActivity(intent)
        dismissWithAnimation()
    }

    private fun openContactInfo(contact: ContactEntry) {
        val contactUri = buildContactUri(contact)
        if (contactUri == null) {
            Toast.makeText(this, "Contact info unavailable", Toast.LENGTH_SHORT).show()
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, contactUri).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        safelyStartActivity(intent)
        dismissWithAnimation()
    }

    private fun buildContactUri(contact: ContactEntry): Uri? {
        if (contact.contactId <= 0L) return null
        return if (!contact.lookupKey.isNullOrBlank()) {
            ContactsContract.Contacts.getLookupUri(contact.contactId, contact.lookupKey)
        } else {
            Uri.withAppendedPath(ContactsContract.Contacts.CONTENT_URI, contact.contactId.toString())
        }
    }

    private fun safelyStartActivity(intent: Intent): Boolean {
        return try {
            startActivity(intent)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun canUninstallApp(targetPackage: String): Boolean {
        return try {
            val info = packageManager.getApplicationInfo(targetPackage, 0)
            val isSystem = (info.flags and ApplicationInfo.FLAG_SYSTEM) != 0
            val isUpdatedSystem = (info.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
            !isSystem || isUpdatedSystem
        } catch (_: Exception) {
            true
        }
    }

    private fun createTwoActionRow(
        leftLabel: String,
        rightLabel: String,
        leftIconRes: Int? = null,
        rightIconRes: Int? = null,
        onLeft: () -> Unit,
        onRight: () -> Unit
    ): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        fun createActionCell(label: String, iconRes: Int?, click: () -> Unit): LinearLayout {
            val cell = LinearLayout(this).apply {
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(12), dp(12), dp(12))
                setOnClickListener { view ->
                    performConfiguredHaptic(view)
                    click()
                }
            }

            if (iconRes != null) {
                val icon = ImageView(this).apply {
                    val iconSize = dp(20)
                    layoutParams = LinearLayout.LayoutParams(iconSize, iconSize).apply {
                        marginEnd = dp(6)
                    }
                    setImageResource(iconRes)
                    scaleType = ImageView.ScaleType.FIT_CENTER
                }
                cell.addView(icon)
            }

            val text = TextView(this).apply {
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT)
                this.text = label
                setTextColor(0xFFF4F4F4.toInt())
                textSize = 17f
                gravity = Gravity.CENTER
            }
            cell.addView(text)
            return cell
        }

        val divider = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(1), ViewGroup.LayoutParams.MATCH_PARENT)
            background = getDrawable(R.drawable.divider_vertical_fade)
        }

        row.addView(createActionCell(leftLabel, leftIconRes, onLeft))
        row.addView(divider)
        row.addView(createActionCell(rightLabel, rightIconRes, onRight))
        return row
    }

    private fun createSingleActionRow(label: String, iconRes: Int, onClick: () -> Unit): LinearLayout {
        return LinearLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            setPadding(0, dp(12), 0, dp(12))
            setOnClickListener { view ->
                performConfiguredHaptic(view)
                onClick()
            }

            addView(ImageView(this@FloatingDialerService).apply {
                layoutParams = LinearLayout.LayoutParams(dp(20), dp(20)).apply {
                    marginEnd = dp(10)
                }
                setImageResource(iconRes)
                scaleType = ImageView.ScaleType.FIT_CENTER
            })

            addView(TextView(this@FloatingDialerService).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                )
                text = label
                setTextColor(0xFFF4F4F4.toInt())
                textSize = 18f
            })
        }
    }

    private fun dismissContextMenuIfOpen(view: View, isLongPress: Boolean = false): Boolean {
        if (contactMenuCard == null) return false
        performConfiguredHaptic(view, isLongPress)
        hideContactContextMenu()
        return true
    }

    private fun hideContactContextMenu() {
        val menu = contactMenuCard ?: return
        (menu.parent as? ViewGroup)?.removeView(menu)
        contactMenuCard = null
    }

    private fun isTouchOutsideContactMenu(event: MotionEvent): Boolean {
        val menu = contactMenuCard ?: return true
        val location = IntArray(2)
        menu.getLocationOnScreen(location)
        val left = location[0].toFloat()
        val top = location[1].toFloat()
        val right = left + menu.width
        val bottom = top + menu.height
        return event.rawX < left || event.rawX > right || event.rawY < top || event.rawY > bottom
    }

    private fun isPackageInstalled(packageName: String): Boolean {
        return try {
            packageManager.getPackageInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun whatsappNumber(raw: String): String? {
        val digits = raw.filter { it.isDigit() }
        if (digits.isBlank()) return null

        val normalized = when {
            digits.startsWith("91") && digits.length >= 12 -> digits
            digits.startsWith("0") && digits.length == 11 -> "91${digits.drop(1)}"
            digits.length == 10 -> "91$digits"
            else -> digits
        }
        return normalized.takeIf { it.length >= 10 }
    }

    private fun scaledOverlaySp(baseSp: Float): Float {
        return baseSp * overlayTextScale
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).toInt()
    }

    private fun toT9Signature(text: String): String {
        val cleaned = text.lowercase().filter { it.isLetterOrDigit() }
        val builder = StringBuilder(cleaned.length)
        cleaned.forEach { c ->
            builder.append(
                when (c) {
                    in 'a'..'c' -> '2'
                    in 'd'..'f' -> '3'
                    in 'g'..'i' -> '4'
                    in 'j'..'l' -> '5'
                    in 'm'..'o' -> '6'
                    in 'p'..'s' -> '7'
                    in 't'..'v' -> '8'
                    in 'w'..'z' -> '9'
                    else -> c
                }
            )
        }
        return builder.toString()
    }

    private fun playOpenAnimation() {
        val card = popupCard ?: return
        val (dx, dy) = iconAnchorDelta(card)
        card.visibility = View.VISIBLE
        card.alpha = 0f
        card.scaleX = 0.90f
        card.scaleY = 0.90f
        card.translationX = dx
        card.translationY = dy

        card.animate().cancel()
        card.animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationX(0f)
            .translationY(0f)
            .setDuration(110L)
            .setInterpolator(motionInterpolator)
            .start()
    }

    private fun dismissWithAnimation(afterDismiss: (() -> Unit)? = null) {
        if (isClosing) return
        isClosing = true

        val card = popupCard
        if (card == null) {
            stopSelf()
            return
        }

        val (dx, dy) = iconAnchorDelta(card)
        card.animate()
            .alpha(0f)
            .scaleX(0.90f)
            .scaleY(0.90f)
            .translationX(dx)
            .translationY(dy)
            .setDuration(110L)
            .setInterpolator(motionInterpolator)
            .withEndAction {
                afterDismiss?.invoke()
                stopSelf()
            }
    }

    private fun iconAnchorDelta(card: View): Pair<Float, Float> {
        val parent = card.parent as? ViewGroup ?: return 0f to 0f

        val anchorX = parent.width * 0.5f
        val anchorY = parent.height * 0.9f

        val cardCenterX = card.x + (card.width / 2f)
        val cardCenterY = card.y + (card.height / 2f)
        return (anchorX - cardCenterX) to (anchorY - cardCenterY)
    }

    private fun isTouchOutsidePopup(event: MotionEvent): Boolean {
        val card = popupCard ?: return true
        val location = IntArray(2)
        card.getLocationOnScreen(location)
        val left = location[0].toFloat()
        val top = location[1].toFloat()
        val right = left + card.width
        val bottom = top + card.height
        return event.rawX < left || event.rawX > right || event.rawY < top || event.rawY > bottom
    }

    private fun removeOverlayImmediate() {
        isOverlayVisible = false
        floatingView?.let { view ->
            try {
                windowManager?.removeViewImmediate(view)
            } catch (_: Exception) {
                try {
                    windowManager?.removeView(view)
                } catch (_: Exception) {
                }
            }
        }
        floatingView = null
        popupCard = null
        appsRow = null
        appsScroller = null
        pageIndicator = null
        indicatorDash1 = null
        indicatorDash2 = null
        contactIconCache.clear()
        refreshToast?.cancel()
        refreshToast = null
        windowManager = null
        isClosing = false
    }
    private fun removeOverlay() {
        isOverlayVisible = false
        floatingView?.let { view ->
            windowManager?.removeView(view)
        }
        floatingView = null
        popupCard = null
        appsRow = null
        appsScroller = null
        pageIndicator = null
        indicatorDash1 = null
        indicatorDash2 = null
        contactIconCache.clear()
        refreshToast?.cancel()
        refreshToast = null
        windowManager = null
        isClosing = false
    }
}
















































