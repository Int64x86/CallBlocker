package com.fundata.callblocker

import android.Manifest
import android.app.Activity
import android.app.role.RoleManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.InputType
import android.telephony.TelephonyManager
import android.view.View
import android.view.accessibility.AccessibilityManager
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.TextView
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.widget.doAfterTextChanged
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.fundata.callblocker.access.CallUiAccessibilityService
import com.fundata.callblocker.data.AppSettings
import com.fundata.callblocker.data.CallRecord
import com.fundata.callblocker.data.DbHelper
import com.fundata.callblocker.data.DefaultDialerResolver
import com.fundata.callblocker.data.DiagnosticsStore
import com.fundata.callblocker.data.SystemCallLogReader
import com.fundata.callblocker.databinding.ActivityMainBinding
import com.fundata.callblocker.databinding.ItemSimAlertSettingsBinding
import com.fundata.callblocker.phone.IncomingCallCoordinator
import com.fundata.callblocker.phone.SimResolver
import com.fundata.callblocker.ui.BlockedAdapter
import com.fundata.callblocker.ui.CallsAdapter
import com.google.android.material.tabs.TabLayout
import java.text.DateFormat
import java.util.Date
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private lateinit var db: DbHelper
    private lateinit var callsAdapter: CallsAdapter
    private lateinit var blockedAdapter: BlockedAdapter
    private lateinit var reader: SystemCallLogReader
    private val uiPrefs by lazy { getSharedPreferences("ui_state", MODE_PRIVATE) }
    private var tabsUnlocked = false
    private var ignoreTabCallback = false
    private var diagnosticsTapCount = 0
    private var lastDiagnosticsTapAt = 0L
    private var diagnosticsUnlocked = false
    private var pendingRingtoneSubscriptionId: Int? = null
    private val callLoader = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())
    private val loadedCalls = ArrayList<CallRecord>()
    private var callSearchQuery = ""
    private var nextCallOffset = 0
    private var callLoading = false
    private var allCallsLoaded = false
    private var callLoadGeneration = 0
    private var firstResume = true

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            refreshCalls()
            refreshSimSettings()
            updateStatus()
            if (missingRequiredPermissions().isEmpty()) requestCallScreeningRole()
        }

    private val callScreeningRoleLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            updateStatus()
        }

    @Suppress("DEPRECATION")
    private val ringtoneLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val subscriptionId = pendingRingtoneSubscriptionId ?: return@registerForActivityResult
            pendingRingtoneSubscriptionId = null
            if (result.resultCode != Activity.RESULT_OK) return@registerForActivityResult

            val pickedUri = result.data
                ?.getParcelableExtra<Uri>(RingtoneManager.EXTRA_RINGTONE_PICKED_URI)
            val customUri = pickedUri?.takeUnless { it == Settings.System.DEFAULT_RINGTONE_URI }
            AppSettings.setRingtoneUri(this, subscriptionId, customUri)
            refreshSimSettings()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        db = DbHelper(this)
        reader = SystemCallLogReader(this)

        callsAdapter = CallsAdapter(db) {
            refreshCalls()
            refreshBlocked()
        }
        blockedAdapter = BlockedAdapter(
            db,
            onChanged = {
                refreshBlocked()
                refreshCalls()
            },
            onEdit = { rule -> showEditDialog(rule) }
        )

        val callsLayoutManager = LinearLayoutManager(this)
        binding.callsList.layoutManager = callsLayoutManager
        binding.callsList.adapter = callsAdapter
        binding.callsList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(recyclerView: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val lastVisible = callsLayoutManager.findLastVisibleItemPosition()
                if (lastVisible >= callsAdapter.itemCount - CALL_LOAD_THRESHOLD) {
                    loadNextCallPage()
                }
            }
        })
        binding.callSearchInput.doAfterTextChanged { text ->
            callSearchQuery = text?.toString().orEmpty().trim()
            applyCallFilter()
            if (callSearchQuery.isNotEmpty()) loadNextCallPage()
        }
        binding.callsSwipeRefresh.setOnRefreshListener {
            refreshCalls()
        }
        binding.callsSwipeRefresh.setOnChildScrollUpCallback { _, _ ->
            binding.callsList.canScrollVertically(-1)
        }
        binding.blockedList.layoutManager = LinearLayoutManager(this)
        binding.blockedList.adapter = blockedAdapter

        setupTabs()
        binding.settingsTitle.setOnClickListener { registerDiagnosticsTap() }
        binding.diagnosticsSwipeRefresh.setOnRefreshListener {
            refreshDiagnostics()
            binding.diagnosticsSwipeRefresh.isRefreshing = false
        }
        binding.diagnosticsSwipeRefresh.setOnChildScrollUpCallback { _, _ ->
            binding.diagnosticsText.canScrollVertically(-1)
        }
        binding.diagnosticsText.keyListener = null
        binding.clearDiagnosticsButton.setOnClickListener {
            DiagnosticsStore.clear(this)
            refreshDiagnostics()
            Toast.makeText(this, "Диагностика очищена", Toast.LENGTH_SHORT).show()
        }
        binding.copyDiagnosticsButton.setOnClickListener {
            val value = binding.diagnosticsText.text?.toString().orEmpty()
            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("Диагностика", value))
            Toast.makeText(this, "Диагностика скопирована", Toast.LENGTH_SHORT).show()
        }

        val setupComplete = uiPrefs.getBoolean(KEY_SETUP_COMPLETE, false)
        if (!setupComplete) {
            AppSettings.setProtectionEnabled(this, false)
        }
        binding.protectionSwitch.isChecked = AppSettings.isProtectionEnabled(this)
        binding.protectionSwitch.isEnabled = setupComplete
        binding.protectionSwitch.setOnCheckedChangeListener { _, checked ->
            AppSettings.setProtectionEnabled(this, checked)
            if (!checked) IncomingCallCoordinator.onCallStateFinished(this)
            updateStatus()
        }

        binding.addBlockedButton.setOnClickListener { showAddDialog() }
        binding.checkPermissionsButton.setOnClickListener { checkPermissions() }

        requestInitialPermissions()
        refreshCalls()
        refreshBlocked()
        refreshSimSettings()
        updateStatus()

        tabsUnlocked = uiPrefs.getBoolean(KEY_SETUP_COMPLETE, false) &&
            isCallScreeningRoleHeld() && isNotificationAccessEnabled()
        setTabsEnabled(tabsUnlocked)
        showPage(if (tabsUnlocked) 1 else 0)
    }

    override fun onResume() {
        super.onResume()
        if (firstResume) {
            firstResume = false
        } else {
            refreshCalls()
        }
        refreshBlocked()
        refreshSimSettings()
        updateStatus()

        if (!isCallScreeningRoleHeld() || !isNotificationAccessEnabled()) {
            tabsUnlocked = false
            setTabsEnabled(false)
            if (binding.tabLayout.selectedTabPosition != DIAGNOSTICS_TAB) showPage(0)
        }
        if (diagnosticsUnlocked) refreshDiagnostics()
    }

    private fun setupTabs() {
        binding.tabLayout.addTab(binding.tabLayout.newTab().setText("Настройки"))
        binding.tabLayout.addTab(binding.tabLayout.newTab().setText("Вызовы"))
        binding.tabLayout.addTab(binding.tabLayout.newTab().setText("Блок"))

        binding.tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) {
                if (ignoreTabCallback) return
                when (tab.position) {
                    0 -> {
                        showPage(0)
                        registerDiagnosticsTap()
                    }
                    1 -> if (tabsUnlocked) {
                        showPage(1)
                        if (loadedCalls.isEmpty() && !callLoading) refreshCalls()
                    } else lockedMessage()
                    2 -> if (tabsUnlocked) {
                        showPage(2)
                        refreshBlocked()
                    } else lockedMessage()
                    DIAGNOSTICS_TAB -> {
                        showPage(DIAGNOSTICS_TAB)
                        refreshDiagnostics()
                    }
                }
            }

            override fun onTabUnselected(tab: TabLayout.Tab) = Unit
            override fun onTabReselected(tab: TabLayout.Tab) {
                if (tab.position == 0) registerDiagnosticsTap()
                if (tab.position == 1) refreshCalls()
                if (tab.position == 2) refreshBlocked()
            }
        })
    }

    private fun lockedMessage() {
        Toast.makeText(
            this,
            "Сначала назначьте фильтр звонков и разрешите доступ к уведомлениям",
            Toast.LENGTH_SHORT
        ).show()
        selectTab(0)
    }

    private fun setTabsEnabled(enabled: Boolean) {
        for (i in 0 until binding.tabLayout.tabCount) {
            binding.tabLayout.getTabAt(i)?.view?.apply {
                val available = i == 0 || i == DIAGNOSTICS_TAB || enabled
                isEnabled = available
                alpha = if (available) 1f else 0.38f
            }
        }
    }

    private fun showPage(page: Int) {
        binding.settingsPage.visibility = if (page == 0) View.VISIBLE else View.GONE
        binding.callsPage.visibility = if (page == 1) View.VISIBLE else View.GONE
        binding.blockedPage.visibility = if (page == 2) View.VISIBLE else View.GONE
        binding.diagnosticsPage.visibility =
            if (page == DIAGNOSTICS_TAB) View.VISIBLE else View.GONE
        selectTab(page)
    }

    private fun selectTab(index: Int) {
        if (binding.tabLayout.selectedTabPosition == index) return
        ignoreTabCallback = true
        binding.tabLayout.getTabAt(index)?.select()
        ignoreTabCallback = false
    }

    private fun checkPermissions() {
        when {
            missingRequiredPermissions().isNotEmpty() -> {
                Toast.makeText(this, "Разрешите доступ к звонкам и телефону", Toast.LENGTH_LONG).show()
                permissionLauncher.launch(missingRequiredPermissions().toTypedArray())
            }
            !isCallScreeningRoleHeld() -> {
                Toast.makeText(this, "Назначьте CallBlocker фильтром звонков", Toast.LENGTH_LONG).show()
                requestCallScreeningRole()
            }
            !isAccessibilityEnabled() -> {
                Toast.makeText(
                    this,
                    "Включите резервное чтение подписи в Accessibility",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            !isNotificationAccessEnabled() -> {
                Toast.makeText(
                    this,
                    "Разрешите доступ к уведомлениям для обработки всплывающего звонка",
                    Toast.LENGTH_LONG
                ).show()
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            }
            else -> {
                tabsUnlocked = true
                uiPrefs.edit().putBoolean(KEY_SETUP_COMPLETE, true).apply()
                AppSettings.setProtectionEnabled(this, true)
                binding.protectionSwitch.isEnabled = true
                binding.protectionSwitch.isChecked = true
                setTabsEnabled(true)
                refreshCalls()
                refreshBlocked()
                updateStatus()
                showPage(1)
                Toast.makeText(this, "Готово", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun showAddDialog() {
        val types = arrayOf("Текст", "Телефон")

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 8, 48, 0)
        }

        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                types
            )
        }

        val wildcardInfo = TextView(this).apply {
            text = "* — любой текст до или после. Например: *Кол-центр, Банк*, *реклама*"
            alpha = 0.68f
            textSize = 13f
            setPadding(0, 12, 0, 8)
        }

        val input = EditText(this).apply {
            hint = "Значение"
            inputType = InputType.TYPE_CLASS_TEXT
        }

        container.addView(spinner)
        container.addView(wildcardInfo)
        container.addView(input)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Добавить блокировку")
            .setView(container)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Добавить", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text.toString().trim()
                if (value.isEmpty()) {
                    input.error = "Введите значение"
                    return@setOnClickListener
                }

                val type = when (spinner.selectedItemPosition) {
                    0 -> DbHelper.TYPE_TEXT
                    else -> DbHelper.TYPE_PHONE
                }

                db.addRule(type, value)
                dialog.dismiss()
                refreshBlocked()
                refreshCalls()
            }
        }

        dialog.show()
    }

    private fun showEditDialog(rule: DbHelper.Rule) {
        val types = arrayOf("Текст", "Телефон")

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 8, 48, 0)
        }

        val spinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@MainActivity,
                android.R.layout.simple_spinner_dropdown_item,
                types
            )
            setSelection(when (rule.type) {
                DbHelper.TYPE_TEXT -> 0
                else -> 1
            })
        }

        val wildcardInfo = TextView(this).apply {
            text = "* — любой текст до или после. Например: *Кол-центр, Банк*, *реклама*"
            alpha = 0.68f
            textSize = 13f
            setPadding(0, 12, 0, 8)
        }

        val input = EditText(this).apply {
            hint = "Значение"
            inputType = InputType.TYPE_CLASS_TEXT
            setText(rule.value)
            setSelection(text.length)
        }

        container.addView(spinner)
        container.addView(wildcardInfo)
        container.addView(input)

        val dialog = AlertDialog.Builder(this)
            .setTitle("Изменить блокировку")
            .setView(container)
            .setNegativeButton("Отмена", null)
            .setPositiveButton("Сохранить", null)
            .create()

        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val value = input.text.toString().trim()
                if (value.isEmpty()) {
                    input.error = "Введите значение"
                    return@setOnClickListener
                }

                val type = when (spinner.selectedItemPosition) {
                    0 -> DbHelper.TYPE_TEXT
                    else -> DbHelper.TYPE_PHONE
                }

                db.removeRule(rule.id)
                db.addRule(type, value)
                dialog.dismiss()
                refreshBlocked()
                refreshCalls()
            }
        }

        dialog.show()
    }

    private fun requestInitialPermissions() {
        val missing = missingRequiredPermissions()

        if (missing.isNotEmpty()) {
            permissionLauncher.launch(missing.toTypedArray())
        } else {
            binding.root.post { requestCallScreeningRole() }
        }
    }

    private fun missingRequiredPermissions(): List<String> =
        listOf(
            Manifest.permission.READ_PHONE_STATE,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.ANSWER_PHONE_CALLS
        ).filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }

    private fun refreshCalls() {
        callLoadGeneration++
        loadedCalls.clear()
        nextCallOffset = 0
        callLoading = false
        allCallsLoaded = false
        callsAdapter.submit(emptyList())
        binding.emptyView.text = "Загрузка..."
        binding.emptyView.visibility = View.VISIBLE
        loadNextCallPage()
    }

    private fun loadNextCallPage() {
        if (callLoading || allCallsLoaded || nextCallOffset >= MAX_CALLS) return

        val generation = callLoadGeneration
        val offset = nextCallOffset
        val limit = minOf(CALL_PAGE_SIZE, MAX_CALLS - offset)
        callLoading = true

        callLoader.execute {
            val page = try {
                reader.readPage(limit, offset)
            } catch (t: Throwable) {
                DiagnosticsStore.saveError("Calls: load page $offset", t)
                SystemCallLogReader.Page(emptyList(), false)
            }

            mainHandler.post {
                if (isDestroyed || generation != callLoadGeneration) return@post

                callLoading = false
                binding.callsSwipeRefresh.isRefreshing = false
                loadedCalls.addAll(page.calls)
                nextCallOffset += page.calls.size
                allCallsLoaded = !page.hasMore || page.calls.isEmpty() ||
                    nextCallOffset >= MAX_CALLS
                applyCallFilter()

                if (callSearchQuery.isNotEmpty() && !allCallsLoaded) {
                    loadNextCallPage()
                }
            }
        }
    }

    private fun applyCallFilter() {
        val query = callSearchQuery.lowercase()
        val queryDigits = query.filter(Char::isDigit)
        val visibleCalls = if (query.isEmpty()) {
            loadedCalls.toList()
        } else {
            loadedCalls.filter { call ->
                sequenceOf(call.number, call.cachedName, call.preferredDisplayName)
                    .filterNotNull()
                    .any { value -> value.contains(query, ignoreCase = true) } ||
                    queryDigits.isNotEmpty() &&
                    call.number.filter(Char::isDigit).contains(queryDigits)
            }
        }

        callsAdapter.submit(visibleCalls)
        binding.emptyView.visibility = if (visibleCalls.isEmpty()) View.VISIBLE else View.GONE
        binding.emptyView.text = when {
            callLoading -> if (query.isEmpty()) "Загрузка..." else "Поиск..."
            query.isNotEmpty() -> "Ничего не найдено"
            else -> "Журнал пуст"
        }
    }

    private fun refreshBlocked() {
        val rules = db.allRules()
        blockedAdapter.submit(rules)
        binding.blockedEmptyView.visibility = if (rules.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun refreshSimSettings() {
        binding.simSettingsContainer.removeAllViews()

        val sims = SimResolver.activeSims(this)
        binding.simSettingsEmptyText.visibility = if (sims.isEmpty()) View.VISIBLE else View.GONE
        binding.simSettingsEmptyText.text = if (
            ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            "Разрешите доступ к телефону для определения SIM"
        } else {
            "Активные SIM не найдены"
        }

        sims.forEach { sim -> addSimSettings(sim) }
    }

    private fun addSimSettings(sim: SimResolver.ActiveSim) {
        val item = ItemSimAlertSettingsBinding.inflate(
            layoutInflater,
            binding.simSettingsContainer,
            false
        )
        val simName = sim.displayName.ifBlank { "SIM ${sim.slotIndex + 1}" }
        item.simNameText.text = "SIM ${sim.slotIndex + 1} — $simName"
        item.ringtoneButton.text = ringtoneButtonText(sim.subscriptionId)
        item.ringtoneButton.setOnClickListener { openRingtonePicker(sim.subscriptionId) }

        item.vibrationSwitch.isChecked =
            AppSettings.isVibrationEnabled(this, sim.subscriptionId)
        item.vibrationSwitch.setOnCheckedChangeListener { _, enabled ->
            AppSettings.setVibrationEnabled(this, sim.subscriptionId, enabled)
        }

        binding.simSettingsContainer.addView(item.root)
    }

    private fun openRingtonePicker(subscriptionId: Int) {
        pendingRingtoneSubscriptionId = subscriptionId
        val currentUri = AppSettings.ringtoneUri(this, subscriptionId)
            ?: Settings.System.DEFAULT_RINGTONE_URI
        ringtoneLauncher.launch(
            Intent(RingtoneManager.ACTION_RINGTONE_PICKER).apply {
                putExtra(RingtoneManager.EXTRA_RINGTONE_TYPE, RingtoneManager.TYPE_RINGTONE)
                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_DEFAULT, true)
                putExtra(RingtoneManager.EXTRA_RINGTONE_SHOW_SILENT, false)
                putExtra(
                    RingtoneManager.EXTRA_RINGTONE_DEFAULT_URI,
                    Settings.System.DEFAULT_RINGTONE_URI
                )
                putExtra(RingtoneManager.EXTRA_RINGTONE_EXISTING_URI, currentUri)
            }
        )
    }

    private fun ringtoneButtonText(subscriptionId: Int): String {
        val customUri = AppSettings.ringtoneUri(this, subscriptionId)
        val uri = customUri
            ?: RingtoneManager.getActualDefaultRingtoneUri(this, RingtoneManager.TYPE_RINGTONE)
        val title = uri?.let { selectedUri ->
            RingtoneManager.getRingtone(this, selectedUri)?.getTitle(this)
        }.orEmpty().ifBlank { "не выбрана" }
        return if (customUri == null) {
            "Мелодия: По умолчанию ($title)"
        } else {
            "Мелодия: $title"
        }
    }

    private fun registerDiagnosticsTap() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastDiagnosticsTapAt > DIAGNOSTICS_TAP_TIMEOUT_MS) {
            diagnosticsTapCount = 0
        }
        lastDiagnosticsTapAt = now
        diagnosticsTapCount++
        if (diagnosticsTapCount < 3) return

        diagnosticsTapCount = 0
        if (!diagnosticsUnlocked) {
            diagnosticsUnlocked = true
            binding.tabLayout.addTab(binding.tabLayout.newTab().setText("Диагностика"))
            setTabsEnabled(tabsUnlocked)
            Toast.makeText(this, "Диагностика открыта", Toast.LENGTH_SHORT).show()
        }
        showPage(DIAGNOSTICS_TAB)
        refreshDiagnostics()
    }

    @Suppress("DEPRECATION")
    private fun installedVersion(): String = try {
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        val versionName = packageInfo.versionName.orEmpty().ifBlank { "неизвестно" }
        "$versionName (${packageInfo.longVersionCode})"
    } catch (t: Throwable) {
        DiagnosticsStore.saveError("Diagnostics: read installed app version", t)
        "неизвестно"
    }

    private fun refreshDiagnostics() {
        val snapshot = DiagnosticsStore.read(this)
        val lastCapture = if (snapshot.time == 0L) {
            "нет данных"
        } else {
            DateFormat.getDateTimeInstance().format(Date(snapshot.time))
        }

        binding.diagnosticsText.setText(buildString {
            appendLine("ПРИЛОЖЕНИЕ")
            appendLine("Версия: ${installedVersion()}")
            appendLine("Устройство: ${Build.MANUFACTURER} ${Build.MODEL}")
            appendLine("Android: ${Build.VERSION.RELEASE} / API ${Build.VERSION.SDK_INT}")
            appendLine()
            appendLine("СОСТОЯНИЕ")
            appendLine("Блокировка: ${yesNo(AppSettings.isProtectionEnabled(this@MainActivity))}")
            appendLine("Фильтр звонков: ${yesNo(isCallScreeningRoleHeld())}")
            appendLine("Accessibility: ${yesNo(isAccessibilityEnabled())}")
            appendLine("Доступ к уведомлениям: ${yesNo(isNotificationAccessEnabled())}")
            appendLine("Звонилка по умолчанию: ${DefaultDialerResolver.packageName(this@MainActivity) ?: "не определена"}")
            appendLine("Телефон: ${permissionState(Manifest.permission.READ_PHONE_STATE)}")
            appendLine("Журнал звонков: ${permissionState(Manifest.permission.READ_CALL_LOG)}")
            appendLine("Контакты: ${permissionState(Manifest.permission.READ_CONTACTS)}")
            appendLine("Управление звонком: ${permissionState(Manifest.permission.ANSWER_PHONE_CALLS)}")
            appendLine("Состояние звонка: ${currentCallState()}")
            appendLine("Правил блокировки: ${db.allRules().size}")
            appendLine()
            appendLine("ПОСЛЕДНИЙ ЗВОНОК")
            appendLine("Время: $lastCapture")
            appendLine("Решение: ${snapshot.decision}")
            appendLine("Входящий номер: ${snapshot.incomingNumber.ifBlank { "не получен" }}")
            appendLine()
            appendLine("УВЕДОМЛЕНИЕ ЗВОНКА")
            appendLine("Владелец: ${snapshot.notificationPackage.ifBlank { "нет данных" }}")
            appendLine("Опубликовал: ${snapshot.notificationOpPackage.ifBlank { "нет данных" }}")
            appendLine("Категория: ${snapshot.notificationCategory.ifBlank { "нет данных" }}")
            appendLine("Текст:")
            appendLine(snapshot.notificationText.ifBlank { "нет данных" })
            appendLine()
            appendLine("ТЕКУЩИЕ ПРАВИЛА")
            val rules = db.allRules()
            if (rules.isEmpty()) {
                appendLine("нет правил")
            } else {
                rules.forEach { rule ->
                    appendLine("#${rule.id} ${rule.type}: ${rule.value}")
                }
            }
            appendLine()
            appendLine("ACCESSIBILITY (${snapshot.packageName.ifBlank { "нет пакета" }})")
            appendLine(snapshot.text.ifBlank { "нет данных" })
            appendLine()
            appendLine("ERRORS (LAST 30)")
            append(snapshot.errors.ifBlank { "No errors recorded" })
        })
    }

    private fun permissionState(permission: String): String = yesNo(
        ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED
    )

    private fun yesNo(value: Boolean): String = if (value) "да" else "нет"

    @Suppress("DEPRECATION")
    private fun currentCallState(): String {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_PHONE_STATE) !=
            PackageManager.PERMISSION_GRANTED
        ) return "нет разрешения"

        return try {
            when ((getSystemService(TELEPHONY_SERVICE) as TelephonyManager).callState) {
                TelephonyManager.CALL_STATE_IDLE -> "IDLE"
                TelephonyManager.CALL_STATE_RINGING -> "RINGING"
                TelephonyManager.CALL_STATE_OFFHOOK -> "OFFHOOK"
                else -> "неизвестно"
            }
        } catch (t: Throwable) {
            DiagnosticsStore.saveError("Diagnostics: read call state", t)
            "ошибка: ${t.javaClass.simpleName}"
        }
    }

    private fun isAccessibilityEnabled(): Boolean {
        val manager = getSystemService(ACCESSIBILITY_SERVICE) as AccessibilityManager
        val expectedClass = CallUiAccessibilityService::class.java.name

        return manager.getEnabledAccessibilityServiceList(
            android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_ALL_MASK
        ).any { info ->
            val serviceInfo = info.resolveInfo?.serviceInfo ?: return@any false
            serviceInfo.packageName == packageName && serviceInfo.name == expectedClass
        }
    }

    private fun isNotificationAccessEnabled(): Boolean =
        NotificationManagerCompat.getEnabledListenerPackages(this).contains(packageName)

    private fun isCallScreeningRoleHeld(): Boolean =
        (getSystemService(ROLE_SERVICE) as RoleManager)
            .isRoleHeld(RoleManager.ROLE_CALL_SCREENING)

    private fun requestCallScreeningRole() {
        if (isCallScreeningRoleHeld()) return
        val roleManager = getSystemService(ROLE_SERVICE) as RoleManager
        callScreeningRoleLauncher.launch(
            roleManager.createRequestRoleIntent(RoleManager.ROLE_CALL_SCREENING)
        )
    }

    private fun updateStatus() {
        val enabled = AppSettings.isProtectionEnabled(this)
        if (binding.protectionSwitch.isChecked != enabled) {
            binding.protectionSwitch.isChecked = enabled
        }
    }

    override fun onDestroy() {
        callLoadGeneration++
        callLoader.shutdownNow()
        super.onDestroy()
    }

    companion object {
        private const val KEY_SETUP_COMPLETE = "setup_complete"
        private const val DIAGNOSTICS_TAB = 3
        private const val DIAGNOSTICS_TAP_TIMEOUT_MS = 1_500L
        private const val CALL_PAGE_SIZE = 40
        private const val CALL_LOAD_THRESHOLD = 8
        private const val MAX_CALLS = 300
    }

}
