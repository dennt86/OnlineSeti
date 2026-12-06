package app.qthrone.mobile.ui

import android.content.Intent
import android.animation.ObjectAnimator
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.SystemClock
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import android.text.format.Formatter
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.lifecycleScope
import app.qthrone.mobile.BuildConfig
import app.qthrone.mobile.R
import app.qthrone.mobile.SagerNet
import app.qthrone.mobile.bg.BaseService
import app.qthrone.mobile.bg.carrier.VkRelayAccount
import app.qthrone.mobile.bg.autoselector.AutoSelectorClient
import app.qthrone.mobile.bg.autoselector.AutoSelectorStatus
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.database.SagerDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Native implementation of the focused home composition from the OnlineSeti interface preview. */
class MobileDashboardFragment : ToolbarFragment() {
    private var statePill: TextView? = null
    private var stateDot: View? = null
    private var powerIcon: ImageView? = null
    private var powerProgress: ProgressBar? = null
    private var powerFrame: FrameLayout? = null
    private var powerCaption: TextView? = null
    private var powerAura: View? = null
    private var powerPulse: ObjectAnimator? = null
    private var renderedPowerState: BaseService.State? = null
    private var relayTransportActive = false
    private var relayProfileId = Long.MIN_VALUE
    private var vkAccountTitle: TextView? = null
    private var vkAccountSummary: TextView? = null
    private var vkAccountAction: TextView? = null
    private var vkAccountReadyForSettings = false
    private var elapsed: TextView? = null
    private var selectedServer: TextView? = null
    private var selectedMeta: TextView? = null
    private var autoBadge: TextView? = null
    private var switchText: TextView? = null
    private var trafficText: TextView? = null
    private var sessionTrafficText: TextView? = null
    private var availableValue: TextView? = null
    private var routingValue: TextView? = null
    private var appRoutingValue: TextView? = null
    private var appRoutingCard: View? = null
    private var russianServicesValue: TextView? = null
    private var emergencyRouteButton: TextView? = null
    private var lastStatus: AutoSelectorStatus = AutoSelectorStatus.IDLE
    private var profileRefreshKey = Long.MIN_VALUE

    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()
    private val green get() = if (MobilePalette.light) Color.rgb(21, 133, 94) else Color.rgb(85, 213, 160)
    private val lineColor get() = if (MobilePalette.light) Color.rgb(205, 216, 225) else Color.rgb(36, 71, 109)

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        val context = requireContext()
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            // Leave room to scroll the last cards clear of the fixed bottom navigation bar.
            setPadding(dp(19), dp(8), dp(19), dp(96))
            background = MobileHomeBackdrop()
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            clipToPadding = false
            addView(column, FrameLayout.LayoutParams(-1, -2))
        }
        // The redesigned home is edge-to-edge; keep its header below the status bar like the other tabs.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, 0)
            insets
        }

        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val brandMark = FrameLayout(context).apply {
            background = rounded(if (MobilePalette.light) Color.rgb(224, 241, 249) else Color.rgb(18, 52, 91), 14)
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_mobile_globe)
                imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context))
                contentDescription = null
            }, FrameLayout.LayoutParams(dp(26), dp(26), Gravity.CENTER))
        }
        header.addView(brandMark, LinearLayout.LayoutParams(dp(42), dp(42)).apply { marginEnd = dp(11) })
        header.addView(TextView(context).apply {
            text = "OnlineSeti"; textSize = 18f; setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD)
            append(android.text.SpannableString(context.getString(R.string.app_name).removePrefix("OnlineSeti")).apply {
                setSpan(android.text.style.ForegroundColorSpan(MobilePalette.muted), 0, length, 0)
                setSpan(android.text.style.StyleSpan(Typeface.NORMAL), 0, length, 0)
            })
        }, LinearLayout.LayoutParams(0, dp(52), 1f))
        column.addView(header)

        val heading = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(2), dp(2), dp(2), dp(13))
        }
        heading.addView(TextView(context).apply {
            text = "ЗАЩИЩЁННОЕ СОЕДИНЕНИЕ"; textSize = 10f; letterSpacing = .11f
            setTextColor(MobilePalette.muted); setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        val pill = LinearLayout(context).apply {
            gravity = Gravity.CENTER; orientation = LinearLayout.HORIZONTAL
            setPadding(dp(10), dp(6), dp(10), dp(6)); background = statusPill(false)
        }
        stateDot = View(context).apply { background = rounded(MobilePalette.muted, 8) }
        pill.addView(stateDot, LinearLayout.LayoutParams(dp(7), dp(7)).apply { marginEnd = dp(7) })
        statePill = TextView(context).apply {
            text = "ВЫКЛЮЧЕНО"; textSize = 10f; letterSpacing = .04f
            setTextColor(MobilePalette.muted); setTypeface(typeface, Typeface.BOLD)
        }
        pill.addView(statePill)
        heading.addView(pill)
        column.addView(heading)

        val connectCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER
            setPadding(dp(18), dp(15), dp(18), dp(15))
            background = connectSurface()
        }
        val powerControl = FrameLayout(context).apply {
            background = powerRing(BaseService.State.Stopped)
            isClickable = true; isFocusable = true
            setOnClickListener {
                animate().cancel()
                scaleX = 1f; scaleY = 1f
                animate().scaleX(.94f).scaleY(.94f).setDuration(85).withEndAction {
                    animate().scaleX(1f).scaleY(1f).setDuration(150).start()
                }.start()
                MobileFeedback.apply(this)
                (requireActivity() as MainActivity).toggleService()
            }
            contentDescription = "Переключить VPN"
        }
        powerControl.setOnLongClickListener {
            if (!DataStore.serviceState.connected) return@setOnLongClickListener false
            MobileAlertDialogBuilder(requireContext()).setTitle("Пауза VPN · трафик может идти напрямую")
                .setItems(arrayOf("Около 5 минут", "Около 15 минут", "Около 30 минут")) { _, i ->
                    app.qthrone.mobile.appwidget.WidgetActionReceiver.pause(requireContext(), listOf(5,15,30)[i])
                }.show()
            true
        }
        powerFrame = powerControl
        powerAura = View(context).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(if (MobilePalette.light) Color.rgb(216, 248, 231) else Color.rgb(20, 91, 67))
                setStroke(dp(1), green)
            }
            alpha = 0f
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        powerControl.addView(powerAura, FrameLayout.LayoutParams(dp(78), dp(78), Gravity.CENTER))
        powerIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_mobile_power)
            imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        powerControl.addView(powerIcon, FrameLayout.LayoutParams(dp(44), dp(44), Gravity.CENTER))
        powerProgress = ProgressBar(context).apply {
            isIndeterminate = true
            indeterminateTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context))
            visibility = View.GONE
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        powerControl.addView(powerProgress, FrameLayout.LayoutParams(dp(42), dp(42), Gravity.CENTER))
        MobileFeedback.apply(powerControl, circle = true)
        val trafficSummary = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = roundedOutline(16)
            contentDescription = "Текущая скорость и трафик за сессию"
        }
        fun trafficMetric(title: String, accent: Int, assign: (TextView) -> Unit): View {
            return LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                addView(TextView(context).apply {
                    text = title; textSize = 8f; letterSpacing = .04f; gravity = Gravity.CENTER
                    setTextColor(accent); setTypeface(typeface, Typeface.BOLD); maxLines = 1
                })
                TextView(context).also { value ->
                    value.textSize = 9f; value.gravity = Gravity.CENTER; value.maxLines = 1
                    value.ellipsize = android.text.TextUtils.TruncateAt.END
                    value.setTextColor(MobilePalette.text); value.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    value.setPadding(0, dp(3), 0, 0)
                    assign(value)
                    addView(value, LinearLayout.LayoutParams(-1, -2))
                }
            }
        }
        trafficSummary.addView(trafficMetric("СКОРОСТЬ", green) { trafficText = it },
            LinearLayout.LayoutParams(0, -1, 1f))
        trafficSummary.addView(View(context).apply {
            setBackgroundColor(if (MobilePalette.light) Color.argb(45, 50, 70, 90) else Color.argb(90, 150, 180, 210))
        }, LinearLayout.LayoutParams(dp(1), dp(32)))
        trafficSummary.addView(trafficMetric("ЗА СЕССИЮ", MobilePalette.accent(context)) { sessionTrafficText = it },
            LinearLayout.LayoutParams(0, -1, 1f))
        connectCard.addView(powerControl, LinearLayout.LayoutParams(dp(104), dp(104)).apply {
            topMargin = dp(8); bottomMargin = dp(8)
        })
        powerCaption = TextView(context).apply {
            text = "Нажмите, чтобы подключиться"; textSize = 16f; gravity = Gravity.CENTER
            setTextColor(MobilePalette.text); setTypeface(typeface, Typeface.BOLD)
        }
        connectCard.addView(powerCaption)
        elapsed = TextView(context).apply {
            text = ""; textSize = 12f; gravity = Gravity.CENTER; setTextColor(MobilePalette.muted)
            setPadding(0, dp(4), 0, 0)
        }
        connectCard.addView(elapsed)
        column.addView(connectCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        column.addView(trafficSummary, LinearLayout.LayoutParams(-1, dp(58)).apply { bottomMargin = dp(14) })

        if (BuildConfig.BUILD_TYPE == "client") {
            val vkCard = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = roundedOutline(18)
                isClickable = true; isFocusable = true
                contentDescription = "Вход в VK для автоматических хешей WDTT и qWDTT"
                setOnClickListener {
                    val intent = Intent(requireContext(), VkRelayActivity::class.java)
                    if (!vkAccountReadyForSettings) intent.putExtra("login", true)
                    startActivity(intent)
                }
                MobileFeedback.apply(this)
            }
            vkCard.addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_mobile_vk)
                imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context))
                contentDescription = null
            }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
            val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            vkAccountTitle = TextView(context).apply {
                text = "Войти в VK"; textSize = 14f; setTextColor(MobilePalette.text)
                setTypeface(typeface, Typeface.BOLD); maxLines = 1
            }
            labels.addView(vkAccountTitle)
            vkAccountSummary = TextView(context).apply {
                text = "Для автоматических хешей WDTT и qWDTT"; textSize = 11f
                setTextColor(MobilePalette.muted); maxLines = 2
                setPadding(0, dp(3), 0, 0)
            }
            labels.addView(vkAccountSummary)
            vkCard.addView(labels, LinearLayout.LayoutParams(0, -2, 1f))
            vkAccountAction = TextView(context).apply {
                text = "Войти  ›"; textSize = 12f; setTextColor(green)
                setTypeface(typeface, Typeface.BOLD)
            }
            vkCard.addView(vkAccountAction)
            column.addView(vkCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
        }

        val connection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(15), dp(14), dp(15), dp(13))
            background = connectionSurface()
            isClickable = true; isFocusable = true
            setOnClickListener {
                val selectorId = AutoSelectorClient.status.value.selectorId
                if (selectorId > 0) startActivity(AutoSelectorStatusActivity.intent(requireContext(), selectorId))
                else (requireActivity() as MainActivity).selectPrimary(R.id.nav_mobile_servers)
            }
        }
        val connectionTop = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        connectionTop.addView(TextView(context).apply {
            text = "ПОДКЛЮЧЕНО ЧЕРЕЗ"; textSize = 10f; letterSpacing = .1f
            setTextColor(MobilePalette.muted); setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        autoBadge = TextView(context).apply {
            text = "АВТО · ВКЛЮЧЕНО"; textSize = 9f; letterSpacing = .02f
            setTextColor(green); setPadding(dp(8), dp(5), dp(8), dp(5)); background = badgeSurface()
        }
        connectionTop.addView(autoBadge)
        connection.addView(connectionTop)
        selectedServer = TextView(context).apply {
            text = "Выберите сервер"; textSize = 17f; setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(7), 0, 0)
        }
        connection.addView(selectedServer)
        selectedMeta = TextView(context).apply {
            text = "Список серверов и проверка связи"; textSize = 12f; setTextColor(MobilePalette.muted)
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END; setPadding(0, dp(3), 0, 0)
        }
        connection.addView(selectedMeta)
        val divider = View(context).apply { setBackgroundColor(Color.argb(24, 255, 255, 255)) }
        connection.addView(divider, LinearLayout.LayoutParams(-1, dp(1)).apply { topMargin = dp(12); bottomMargin = dp(9) })
        val footer = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        switchText = TextView(context).apply {
            text = "Автопереключение ожидает запуск"; textSize = 11f; setTextColor(MobilePalette.muted)
            maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
        }
        footer.addView(switchText, LinearLayout.LayoutParams(0, -2, 1f))
        footer.addView(TextView(context).apply {
            text = "Диагностика"; textSize = 10f; setTextColor(MobilePalette.accent(context))
            setTypeface(typeface, Typeface.BOLD); setPadding(dp(8), dp(6), dp(2), dp(6))
            isClickable = true; isFocusable = true
            setOnClickListener { showConnectionDiagnostics() }
            contentDescription = "Открыть диагностику VPN"
        })
        footer.addView(TextView(context).apply {
            text = "›"; textSize = 21f; gravity = Gravity.CENTER
            setTextColor(MobilePalette.muted); minWidth = dp(24)
        })
        connection.addView(footer)
        column.addView(connection, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        if (BuildConfig.BUILD_TYPE != "client") {
            emergencyRouteButton = TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = 14f
                setTypeface(typeface, Typeface.BOLD)
                minHeight = dp(48)
                background = roundedOutline(14).also { it.setStroke(dp(1), Color.rgb(255, 170, 70)) }
                setOnClickListener {
                    val enabled = !DataStore.emergencyRouteAll
                    DataStore.emergencyRouteAll = enabled
                    if (DataStore.serviceState.started) SagerNet.reloadService()
                    updateEmergencyRouteButton()
                    Toast.makeText(context, getString(if (enabled) R.string.qmobile_emergency_route_on else R.string.qmobile_emergency_route_off), Toast.LENGTH_SHORT).show()
                }
                MobileFeedback.apply(this)
            }
            column.addView(emergencyRouteButton, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })
            updateEmergencyRouteButton()
        }

        if (BuildConfig.BUILD_TYPE != "client") {
            val quick = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
            quick.addView(summaryCard("УЗЛОВ ДОСТУПНО", "—") { (requireActivity() as MainActivity).selectPrimary(R.id.nav_mobile_servers) }
                .also { availableValue = it.tag as? TextView },
                LinearLayout.LayoutParams(0, dp(72), 1f).apply { marginEnd = dp(5) })
            quick.addView(summaryCard("МАРШРУТИЗАЦИЯ", "Настроить") {
                (requireActivity() as MainActivity).selectPrimary(R.id.nav_route)
            }.also { routingValue = it.tag as? TextView },
                LinearLayout.LayoutParams(0, dp(72), 1f).apply { marginStart = dp(5) })
            column.addView(quick)

        }

        val compactSettings = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        compactSettings.addView(summaryCard("ПРИЛОЖЕНИЯ", "Настроить") {
            startActivity(Intent(requireContext(), AppManagerActivity::class.java))
        }.also {
            appRoutingCard = it
            it.background = summaryTintSurface(MobilePalette.accent(context), Color.rgb(14, 45, 79), Color.rgb(235, 246, 252))
            appRoutingValue = it.tag as? TextView
        }, LinearLayout.LayoutParams(0, dp(78), 1f).apply { marginEnd = dp(5) })
        compactSettings.addView(summaryCard("СЕРВИСЫ РФ", "Настроить") {
            startActivity(Intent(requireContext(), RussianServicesActivity::class.java))
        }.also {
            it.background = summaryTintSurface(green, Color.rgb(13, 48, 47), Color.rgb(233, 248, 241))
            russianServicesValue = it.tag as? TextView
        }, LinearLayout.LayoutParams(0, dp(78), 1f).apply { marginStart = dp(5) })
        column.addView(compactSettings, LinearLayout.LayoutParams(-1, dp(78)).apply { topMargin = dp(10) })

        val support = LinearLayout(context).apply {
            gravity = Gravity.CENTER; background = roundedOutline(); setPadding(dp(12), dp(11), dp(12), dp(11))
            isClickable = true; isFocusable = true
            setOnClickListener { runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(OnlinesetiLinks.BOT))) } }
        }
        support.addView(TextView(context).apply {
            text = "ⓘ"; textSize = 17f; setTextColor(MobilePalette.accent(context))
        }, LinearLayout.LayoutParams(dp(28), -2))
        support.addView(TextView(context).apply {
            text = "Подписка и поддержка"; textSize = 13f; setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        support.addView(TextView(context).apply { text = "›"; textSize = 22f; setTextColor(MobilePalette.muted) })
        column.addView(support, LinearLayout.LayoutParams(-1, dp(48)).apply { topMargin = dp(11) })
        return scroll
    }

    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        viewLifecycleOwner.lifecycleScope.launch {
            while (true) { updateConnection(); delay(700) }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            AutoSelectorClient.status.collect { lastStatus = it; updateSelector(it) }
        }
        loadProfileCount()
        refreshVkAccountCard()
    }

    override fun onResume() {
        super.onResume(); updateConnection(); updateSelector(AutoSelectorClient.status.value); loadProfileCount(); refreshVkAccountCard()
    }

    private fun updateConnection() {
        val state = DataStore.serviceState
        val connected = state.connected
        val transitioning = state == BaseService.State.Connecting || state == BaseService.State.Stopping
        statePill?.text = when (state) {
            BaseService.State.Connected -> "ПОДКЛЮЧЕНО"
            BaseService.State.Connecting -> if (DataStore.waitingForPhysicalNetwork) "ОЖИДАНИЕ СЕТИ" else "ПОДКЛЮЧЕНИЕ"
            BaseService.State.Stopping -> "ОТКЛЮЧЕНИЕ"
            else -> "ЗАЩИТА ВЫКЛЮЧЕНА"
        }
        val color = when (state) {
            BaseService.State.Connected -> green
            BaseService.State.Connecting, BaseService.State.Stopping -> Color.rgb(255, 201, 120)
            else -> MobilePalette.muted
        }
        statePill?.setTextColor(color)
        (statePill?.parent as? View)?.background = statusPill(connected, transitioning)
        stateDot?.background = rounded(color, 8)
        powerCaption?.text = when (state) {
            BaseService.State.Connected -> "Защита включена"
            BaseService.State.Connecting -> if (DataStore.waitingForPhysicalNetwork) "Ожидание сети…" else "Подключение…"
            BaseService.State.Stopping -> "Отключение…"
            else -> "Нажмите, чтобы подключиться"
        }
        elapsed?.text = if (connected && DataStore.mobileConnectedAt > 0) {
            "Защита включена · ${formatElapsed((SystemClock.elapsedRealtime() - DataStore.mobileConnectedAt).coerceAtLeast(0) / 1000)}"
        } else ""
        powerIcon?.imageTintList = android.content.res.ColorStateList.valueOf(if (connected) green else if (transitioning) Color.rgb(255, 201, 120) else MobilePalette.muted)
        powerProgress?.visibility = if (transitioning) View.VISIBLE else View.GONE
        powerIcon?.visibility = if (transitioning) View.INVISIBLE else View.VISIBLE
        if (renderedPowerState != state) {
            renderedPowerState = state
            powerFrame?.let { it.background = powerRing(state); MobileFeedback.apply(it, circle = true) }
            if (connected) startPowerPulse() else stopPowerPulse()
        }
        updateRelayAnimationProfile(connected)
        powerFrame?.contentDescription = when (state) {
            BaseService.State.Connected -> "Отключить VPN"
            BaseService.State.Connecting -> "Подключение VPN"
            BaseService.State.Stopping -> "Отключение VPN"
            else -> "Подключить VPN"
        }
        updateRoutingCard()
        updateSelector(lastStatus)
        updateEmergencyRouteButton()
        updateRussianServicesSummary()
        updateTrafficDisplay()
    }

    private fun updateTrafficDisplay() {
        val target = trafficText ?: return
        val snapshot = latestTraffic
        val connected = DataStore.serviceState.connected
        target.text = "↑ ${formatRate(if (connected) snapshot.txRate else 0)}   ↓ ${formatRate(if (connected) snapshot.rxRate else 0)}"
        target.alpha = if (connected) 1f else .62f
        sessionTrafficText?.text = if (connected) {
            "↑ ${Formatter.formatFileSize(requireContext(), snapshot.txTotal)}   ↓ ${Formatter.formatFileSize(requireContext(), snapshot.rxTotal)}"
        } else "↑ —   ↓ —"
    }

    /** Extra transport and selector context for debug builds, inspired by community connection-detail screens. */
    private fun showConnectionDiagnostics() {
        val context = context ?: return
        val selector = AutoSelectorClient.status.value
        val profileId = selector.selectedId.takeIf { selector.active && it > 0 } ?: DataStore.selectedProxy
        viewLifecycleOwner.lifecycleScope.launch {
        val profileType = withContext(Dispatchers.IO) {
            runCatching { SagerDatabase.proxyDao.getById(profileId)?.displayType().orEmpty() }.getOrDefault("")
        }
        val state = DataStore.serviceState
        val traffic = latestTraffic
        val active = state.connected
        val status = when (state) {
            BaseService.State.Connected -> "Подключено"
            BaseService.State.Connecting -> if (DataStore.waitingForPhysicalNetwork) "Ожидает подтверждённую сеть" else "Подключается"
            BaseService.State.Stopping -> "Отключается"
            else -> "Отключено"
        }
        val selected = selector.selectedName.takeIf { selector.active && it.isNotBlank() }
            ?: selectedServer?.text?.toString()?.takeIf { active && it.isNotBlank() }
            ?: "—"
        val selectorInfo = if (selector.active) {
            "Автовыбор: ${selector.membersAlive} из ${selector.membersTotal} узлов доступны" +
                (if (selector.suspended) "\nПроверки приостановлены до восстановления сети" else "")
        } else "Автовыбор: не активен"
        val error = DataStore.serviceError.trim().takeIf { it.isNotEmpty() }
        val uptime = if (active && DataStore.mobileConnectedAt > 0) {
            formatElapsed((SystemClock.elapsedRealtime() - DataStore.mobileConnectedAt).coerceAtLeast(0) / 1000)
        } else "—"
        val report = buildString {
            appendLine("Состояние: $status")
            if (profileType.isNotBlank()) appendLine("Транспорт: $profileType")
            appendLine("Активный узел: $selected")
            appendLine(selectorInfo)
            appendLine("Работает: $uptime")
            appendLine("Скорость: ↑ ${formatRate(if (active) traffic.txRate else 0)}  ↓ ${formatRate(if (active) traffic.rxRate else 0)}")
            append("За сессию: ↑ ${Formatter.formatFileSize(context, if (active) traffic.txTotal else 0)}  ↓ ${Formatter.formatFileSize(context, if (active) traffic.rxTotal else 0)}")
            if (selector.lastSwitchMs > 0) appendLine("\nПоследнее переключение: ${AutoSelectorTexts.ago(context, selector.lastSwitchMs)}")
            if (selector.lastSwitchReason.isNotBlank()) append("Причина переключения: ${selector.lastSwitchReason}")
            if (error != null) append("\n\nОшибка сервиса: $error")
        }
        if (!isAdded) return@launch
        MobileAlertDialogBuilder(context)
            .setTitle("Диагностика подключения")
            .setMessage(report)
            .setNeutralButton(if (active) "Проверить связь" else "Подключить VPN") { _, _ ->
                val host = activity as? MainActivity ?: return@setNeutralButton
                if (!DataStore.serviceState.connected) {
                    if (!active && DataStore.serviceState == BaseService.State.Stopped) host.toggleService()
                    else android.widget.Toast.makeText(host, "Дождитесь подключения VPN", android.widget.Toast.LENGTH_LONG).show()
                    return@setNeutralButton
                }
                android.widget.Toast.makeText(host, "Проверяем соединение…", android.widget.Toast.LENGTH_SHORT).show()
                viewLifecycleOwner.lifecycleScope.launch {
                    val result = withContext(Dispatchers.IO) { runCatching { host.urlTest() } }
                    MobileAlertDialogBuilder(host).setTitle("Проверка соединения")
                        .setMessage(result.fold({ if (it > 0) "Ответ получен за $it мс" else "Соединение установлено" },
                            { error ->
                                val reason = error.message.orEmpty().replace(Regex("""https?://\S+"""), "[адрес]").take(180)
                                when {
                                    !DataStore.serviceState.connected -> "VPN отключён. Сначала подключитесь."
                                    reason.contains("not started") -> "Служба VPN ещё не готова. Повторите проверку."
                                    reason.contains("timeout", true) || reason.contains("deadline") -> "Контрольный адрес не ответил вовремя."
                                    reason.contains("lookup") -> "Ошибка DNS при проверке соединения."
                                    else -> "Ошибка проверки: " + reason.ifBlank { error.javaClass.simpleName }
                                }
                            }))
                        .setPositiveButton(android.R.string.ok, null).show()
                }
            }
            .setPositiveButton(android.R.string.ok, null)
            .show()
        }
    }

    private fun formatRate(bytesPerSecond: Long): String =
        "${Formatter.formatFileSize(requireContext(), bytesPerSecond)}/с"

    companion object {
        private data class TrafficSnapshot(val txRate: Long, val rxRate: Long, val txTotal: Long, val rxTotal: Long)
        @Volatile private var latestTraffic = TrafficSnapshot(0, 0, 0, 0)
        fun onTrafficUpdate(txRate: Long, rxRate: Long, txTotal: Long, rxTotal: Long) {
            latestTraffic = TrafficSnapshot(
                txRate.coerceAtLeast(0), rxRate.coerceAtLeast(0),
                txTotal.coerceAtLeast(0), rxTotal.coerceAtLeast(0),
            )
        }
    }

    private fun startPowerPulse() {
        val aura = powerAura ?: return
        aura.visibility = View.VISIBLE
        powerPulse?.cancel()
        val relay = relayTransportActive
        aura.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(if (relay) Color.rgb(9, 112, 124) else if (MobilePalette.light) Color.rgb(216, 248, 231) else Color.rgb(20, 91, 67))
            setStroke(dp(1), if (relay) Color.rgb(63, 224, 232) else green)
        }
        aura.alpha = if (relay) .16f else .22f
        aura.scaleX = if (relay) .84f else .92f; aura.scaleY = if (relay) .84f else .92f
        if (relay) powerIcon?.imageTintList = android.content.res.ColorStateList.valueOf(Color.rgb(81, 231, 236))
        powerPulse = ObjectAnimator.ofPropertyValuesHolder(
            aura,
            android.animation.PropertyValuesHolder.ofFloat(View.ALPHA, if (relay) .16f else .22f, if (relay) .92f else .78f),
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_X, if (relay) .84f else .92f, if (relay) 1.18f else 1.08f),
            android.animation.PropertyValuesHolder.ofFloat(View.SCALE_Y, if (relay) .84f else .92f, if (relay) 1.18f else 1.08f),
        ).apply {
            // Relay tunnels use a distinct, faster cyan pulse; ordinary VPN keeps the calm green breathing ring.
            duration = if (relay) 760 else 1900
            repeatCount = ObjectAnimator.INFINITE
            repeatMode = ObjectAnimator.REVERSE
            start()
        }
    }

    private fun stopPowerPulse() {
        powerPulse?.cancel(); powerPulse = null
        powerAura?.apply { alpha = 0f; scaleX = 1f; scaleY = 1f; visibility = View.GONE }
        powerIcon?.imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(requireContext()))
    }

    private fun updateRelayAnimationProfile(connected: Boolean) {
        if (!connected) {
            relayProfileId = Long.MIN_VALUE
            if (relayTransportActive) {
                relayTransportActive = false
                if (DataStore.serviceState.connected) startPowerPulse()
            }
            return
        }
        val status = AutoSelectorClient.status.value
        val profileId = status.selectedId.takeIf { status.active && it > 0 } ?: DataStore.selectedProxy
        if (profileId <= 0 || relayProfileId == profileId) return
        relayProfileId = profileId
        viewLifecycleOwner.lifecycleScope.launch {
            val isRelay = withContext(Dispatchers.IO) {
                runCatching {
                    SagerDatabase.proxyDao.getById(profileId)?.displayType()?.contains("wdtt", ignoreCase = true) == true
                }.getOrDefault(false)
            }
            if (!isAdded || relayProfileId != profileId) return@launch
            if (relayTransportActive != isRelay) {
                relayTransportActive = isRelay
                if (DataStore.serviceState.connected) startPowerPulse()
            }
        }
    }

    private fun refreshVkAccountCard() {
        if (BuildConfig.BUILD_TYPE != "client" || vkAccountTitle == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { runCatching { VkRelayAccount.uiInfo() }.getOrNull() } ?: return@launch
            if (!isAdded) return@launch
            vkAccountReadyForSettings = info.linked && info.autoJsTokenReady && !info.needsRelink
            vkAccountTitle?.text = when {
                info.linked && info.autoJsTokenReady && !info.needsRelink -> "VK подключён · ${info.displayName}"
                info.linked -> "Подтвердить вход VK"
                else -> "Войти в VK"
            }
            vkAccountAction?.text = when {
                vkAccountReadyForSettings -> "Настройки  ›"
                info.linked -> "Подтвердить  ›"
                else -> "Войти  ›"
            }
            vkAccountSummary?.text = when {
                info.linked && info.autoJsTokenReady && !info.needsRelink -> "Автоматические хеши WDTT и qWDTT восстановлены"
                info.linked -> "Нужно подтвердить аккаунт для автоматических хешей"
                else -> "Для автоматических хешей WDTT и qWDTT"
            }
        }
    }

    private fun updateEmergencyRouteButton() {
        emergencyRouteButton?.apply {
            text = getString(if (DataStore.emergencyRouteAll) R.string.qmobile_emergency_route_disable else R.string.qmobile_emergency_route_enable)
            setTextColor(if (DataStore.emergencyRouteAll) Color.rgb(255, 190, 110) else MobilePalette.text)
            isEnabled = DataStore.serviceState != BaseService.State.Stopping
            alpha = if (isEnabled) 1f else .55f
        }
    }

    private fun updateSelector(value: AutoSelectorStatus) {
        if (DataStore.serviceState.connected) {
            val unavailable = value.active && value.membersTotal > 0 &&
                value.membersProbed >= value.membersTotal && value.membersAlive == 0
            val waiting = value.active && (value.suspended || value.membersQualified == 0)
            val tint = when {
                unavailable -> Color.rgb(255,91,95)
                waiting -> Color.rgb(255,185,65)
                relayTransportActive -> Color.rgb(81,231,236)
                else -> green
            }
            powerIcon?.imageTintList = android.content.res.ColorStateList.valueOf(tint)
            stateDot?.background = rounded(tint, 8)
            powerCaption?.text = when {
                value.suspended -> "Ожидание сети"
                unavailable -> "Нет доступных узлов"
                waiting -> "Проверяем узлы…"
                else -> "VPN подключён · удерживайте для паузы"
            }
        }
        val connected = DataStore.serviceState.connected
        val auto = connected && value.active
        autoBadge?.text = if (auto) "АВТО · ВКЛЮЧЕНО" else if (connected) "РУЧНОЙ РЕЖИМ" else "ОЖИДАНИЕ"
        autoBadge?.setTextColor(if (auto) green else MobilePalette.muted)
        autoBadge?.background = badgeSurface(auto)
        if (auto) {
            selectedServer?.text = value.selectedName.ifBlank { "Выбор сервера…" }
            selectedMeta?.text = value.selectorName.ifBlank { "Автоматический выбор · ${value.membersAlive}/${value.membersTotal} доступно" }
            switchText?.text = when {
                value.suspended -> "Ожидание сети"
                value.lastSwitchMs > 0 -> "Последнее переключение · ${AutoSelectorTexts.ago(requireContext(), value.lastSwitchMs)}"
                else -> "При сбое выберем другой доступный узел"
            }
            if (value.membersTotal > 0) availableValue?.text = "${value.membersAlive} из ${value.membersTotal}"
        } else if (connected) {
            switchText?.text = "Автопереключение выключено"
            val key = DataStore.selectedProxy
            if (profileRefreshKey != key) {
                profileRefreshKey = key
                viewLifecycleOwner.lifecycleScope.launch {
                    val profile = withContext(Dispatchers.IO) { SagerDatabase.proxyDao.getById(key) }
                    if (DataStore.selectedProxy == key && !AutoSelectorClient.status.value.active) {
                        selectedServer?.text = profile?.displayName() ?: "Текущий профиль"
                        selectedMeta?.text = profile?.displayType() ?: "Подключение активно"
                    }
                }
            }
        } else {
            selectedServer?.text = "VPN не подключён"
            selectedMeta?.text = "После подключения здесь появится активный сервер"
            switchText?.text = "Автоматический выбор будет показан здесь"
        }
    }

    private fun loadProfileCount() {
        if (!isAdded || availableValue == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) { SagerDatabase.proxyDao.getAll().size }
            val status = AutoSelectorClient.status.value
            availableValue?.text = if (status.active && status.membersTotal > 0) "${status.membersAlive} из ${status.membersTotal}" else "$count профилей"
        }
        viewLifecycleOwner.lifecycleScope.launch {
            val route = withContext(Dispatchers.IO) {
                runCatching {
                    app.qthrone.mobile.database.RouteManager.current().let {
                        it.default_outbound_id to !it.isEmpty()
                    }
                }.getOrNull()
            }
            val routeText = when {
                route == null -> "Настроить"
                route.second -> "По правилам"
                route.first == app.qthrone.mobile.route.OutboundIds.DIRECT -> "Напрямую"
                route.first == app.qthrone.mobile.route.OutboundIds.BLOCK -> "Блокировка"
                route.first == app.qthrone.mobile.route.OutboundIds.WARP_BYPASS -> "Обход WARP"
                else -> "Через прокси"
            }
            if (!(DataStore.proxyApps && DataStore.bypass)) routingValue?.text = routeText
        }
    }

    private fun updateRoutingCard() {
        val bypassEnabled = DataStore.proxyApps && DataStore.bypass
        val selectedCount = DataStore.individual.lineSequence().count { it.isNotBlank() }
        if (bypassEnabled) {
            appRoutingValue?.text = if (selectedCount == 0) "Список пуст" else "Напрямую · $selectedCount"
            appRoutingCard?.contentDescription = if (selectedCount == 0) {
                "Список приложений для обхода VPN пуст. Нажмите, чтобы настроить."
            } else {
                "$selectedCount приложений направляются напрямую в обход туннеля. Они всё ещё могут определить, что VPN включён. Нажмите, чтобы настроить."
            }
        } else if (DataStore.proxyApps) {
            appRoutingValue?.text = if (selectedCount == 0) "Не выбрано" else "Через VPN · $selectedCount"
            appRoutingCard?.contentDescription = "Через VPN идут только приложения из списка. Нажмите, чтобы настроить."
        } else {
            appRoutingValue?.text = "Все через VPN"
            appRoutingCard?.contentDescription = "Все приложения используют VPN. Нажмите, чтобы настроить исключения."
        }
    }

    private fun updateRussianServicesSummary() {
        val apps = DataStore.russianAppsDirect
        val sites = DataStore.russianSitesCellularDirect
        russianServicesValue?.text = when {
            apps && sites -> "Приложения + сайты"
            apps -> "Приложения"
            sites -> "Сайты · мобильная сеть"
            else -> "Не настроено"
        }
    }

    private fun formatElapsed(seconds: Long): String {
        val hours = seconds / 3600
        val minutes = seconds / 60 % 60
        val remainder = seconds % 60
        return if (hours > 0) "%02d:%02d:%02d".format(hours, minutes, remainder) else "%02d:%02d".format(minutes, remainder)
    }

    private fun summaryCard(title: String, initial: String, callback: () -> Unit) = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(9), dp(10), dp(8)); background = roundedOutline(17)
        isClickable = true; isFocusable = true; setOnClickListener { callback() }
        addView(TextView(requireContext()).apply {
            text = title; textSize = 9f; letterSpacing = .05f; setTextColor(MobilePalette.muted)
            setTypeface(typeface, Typeface.BOLD); maxLines = 1
        })
        val value = TextView(requireContext()).apply {
            text = initial; textSize = 13f; setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD); maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(5), 0, 0)
        }
        addView(value); tag = value
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }
    private fun roundedOutline(radius: Int = 15) = GradientDrawable().apply {
        setColor(if (MobilePalette.light) MobilePalette.surface else Color.rgb(12, 34, 64))
        cornerRadius = dp(radius).toFloat(); setStroke(dp(1), lineColor)
    }
    private fun summaryTintSurface(tint: Int, darkFill: Int, lightFill: Int) = GradientDrawable().apply {
        setColor(if (MobilePalette.light) lightFill else darkFill)
        cornerRadius = dp(17).toFloat()
        setStroke(dp(1), Color.argb(150, Color.red(tint), Color.green(tint), Color.blue(tint)))
    }
    private fun connectSurface() = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        if (MobilePalette.light) intArrayOf(MobilePalette.surface, MobilePalette.surface)
        else intArrayOf(Color.rgb(16, 45, 82), Color.rgb(10, 32, 64))).apply {
        cornerRadius = dp(26).toFloat(); setStroke(dp(1), lineColor)
    }
    private fun powerRing(state: BaseService.State) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        val connected = state == BaseService.State.Connected
        val transitioning = state == BaseService.State.Connecting || state == BaseService.State.Stopping
        setColor(when {
            connected -> if (MobilePalette.light) Color.rgb(224, 248, 235) else Color.rgb(13, 62, 49)
            transitioning -> if (MobilePalette.light) Color.rgb(255, 246, 225) else Color.rgb(77, 54, 27)
            else -> if (MobilePalette.light) Color.rgb(232, 239, 244) else Color.rgb(25, 43, 62)
        })
        val stroke = when {
            connected -> green
            transitioning -> Color.rgb(255, 201, 120)
            else -> if (MobilePalette.light) Color.rgb(149, 169, 184) else Color.rgb(78, 105, 132)
        }
        setStroke(dp(if (connected || transitioning) 2 else 1), stroke)
    }
    private fun connectionSurface() = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        if (MobilePalette.light) intArrayOf(Color.rgb(237, 248, 245), Color.rgb(230, 243, 241))
        else intArrayOf(Color.rgb(16, 47, 71), Color.rgb(13, 40, 66))).apply {
        cornerRadius = dp(21).toFloat(); setStroke(dp(1), if (MobilePalette.light) Color.rgb(133, 197, 173) else Color.rgb(42, 98, 71))
    }
    private fun badgeSurface(enabled: Boolean = true) = GradientDrawable().apply {
        setColor(if (enabled) if (MobilePalette.light) Color.rgb(221, 242, 233) else Color.rgb(18, 58, 51) else if (MobilePalette.light) Color.rgb(232, 236, 239) else Color.rgb(32, 48, 67))
        cornerRadius = dp(99).toFloat(); setStroke(dp(1), if (enabled) if (MobilePalette.light) Color.rgb(139, 202, 175) else Color.rgb(43, 116, 88) else lineColor)
    }
    private fun statusPill(enabled: Boolean, transitioning: Boolean = false) = GradientDrawable().apply {
        val tint = when {
            transitioning -> Color.rgb(255, 201, 120)
            enabled -> green
            else -> lineColor
        }
        setColor(when {
            transitioning -> if (MobilePalette.light) Color.rgb(255, 246, 225) else Color.rgb(77, 54, 27)
            enabled -> if (MobilePalette.light) Color.rgb(223, 243, 235) else Color.rgb(11, 55, 46)
            else -> if (MobilePalette.light) Color.rgb(232, 236, 239) else Color.rgb(24, 43, 66)
        })
        cornerRadius = dp(99).toFloat(); setStroke(dp(1), tint)
    }

    override fun onDestroyView() {
        stopPowerPulse()
        renderedPowerState = null
        powerFrame = null; powerIcon = null; powerProgress = null; powerCaption = null
        vkAccountTitle = null; vkAccountSummary = null; vkAccountAction = null
        vkAccountReadyForSettings = false
        super.onDestroyView()
    }
}
