package app.qthrone.mobile.ui

import app.qthrone.mobile.bg.carrier.NativeConnectionStatus
import app.qthrone.mobile.bg.carrier.connectionProgress

import android.content.Intent
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import app.qthrone.mobile.update.UpdateAvailability
import app.qthrone.mobile.update.UpdateManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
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
    private var orbit: PowerOrbit? = null
    private var chart: RateChart? = null
    private var upload: TextView? = null
    private var updateDot: View? = null
    private var avatar: ImageView? = null
    private var network: TextView? = null
    private var ping: TextView? = null
    private var transport = ""
    private var manualServerName = ""
    private var priorNetwork = ""
    private var offline = false
    private var networkChangeAt = 0L
    private var powerIcon: ImageView? = null
    private var powerFrame: FrameLayout? = null
    private var powerCaption: TextView? = null
    private var relayProfileId = Long.MIN_VALUE
    private var vkAccountTitle: TextView? = null
    private var vkAccountSummary: TextView? = null
    private var vkAccountAction: TextView? = null
    private var vkAccountReadyForSettings = false
    private var elapsed: TextView? = null
    private var selectedServer: TextView? = null
    private var networkIcon: ImageView? = null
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

    private val stacked: Boolean
        get() = resources.configuration.run { screenWidthDp < 320 * fontScale }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        val context = requireContext()
        val column = LinearLayout(context).apply {
            minimumWidth = dp(resources.configuration.screenWidthDp)
            orientation = LinearLayout.VERTICAL
            // Leave room to scroll the last cards clear of the fixed bottom navigation bar.
            setPadding(dp(14), dp(8), dp(14), dp(96))
            background = if (MobilePalette.light || MobilePalette.oled) android.graphics.drawable.ColorDrawable(MobilePalette.background)
                else GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(0xff030e21.toInt(),0xff010c20.toInt(),0xff041328.toInt()))
        }
        val scroll = ScrollView(context).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,ViewGroup.LayoutParams.MATCH_PARENT)
            isFillViewport = true
            clipToPadding = true
            addView(column, FrameLayout.LayoutParams(-1, -2))
        }
        // The redesigned home is edge-to-edge; keep its header below the status bar like the other tabs.
        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, 0)
            insets
        }

        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_dashboard_shield)
            if (resources.configuration.run { screenWidthDp < 240 * fontScale }) visibility = View.GONE
            imageTintList = android.content.res.ColorStateList.valueOf(if (MobilePalette.light) green else PowerOrbit.Mode.WDTT.color)
        }, LinearLayout.LayoutParams(dp(35),dp(35)).apply { marginEnd = dp(9) })
        header.addView(TextView(context).apply {
            text = "OnlineSeti VPN"
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 2
            textSize = 26f
            androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 12, 26, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
        }, LinearLayout.LayoutParams(0,dp(52),1f).apply { gravity = Gravity.CENTER_VERTICAL })
        header.addView(TextView(context).apply {
            text = if (BuildConfig.BUILD_TYPE == "client") "CLIENT" else "PRO"
            textSize = 14f
            setTextColor(Color.WHITE)
            setTypeface(typeface,Typeface.BOLD)
            setPadding(dp(6),dp(2),dp(6),dp(2))
            background = rounded(Color.rgb(0,116,205),6)
        }, LinearLayout.LayoutParams(-2,-2).apply { marginStart = dp(7) })

        val gear = FrameLayout(context).apply {
            contentDescription = getString(R.string.ux_more_settings)
            setOnClickListener { (requireActivity() as MainActivity).displayFragment(MobileMoreFragment()) }
            addView(ImageView(context).apply {
                setImageResource(R.drawable.ic_dashboard_gear)
                imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.muted)
            }, FrameLayout.LayoutParams(dp(31),dp(31),Gravity.CENTER))
            updateDot = View(context).apply {
                background = rounded(Color.rgb(255,185,28),9)
                visibility = View.GONE
            }
            addView(updateDot,FrameLayout.LayoutParams(dp(10),dp(10),Gravity.END or Gravity.TOP).apply {
                topMargin = dp(4); marginEnd = dp(4)
            })
        }
        header.addView(gear,LinearLayout.LayoutParams(dp(48),dp(48)))
        column.addView(header)
        val connectCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(0,dp(4),0,dp(20))
        }
        val powerControl = FrameLayout(context).apply {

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
            contentDescription = getString(R.string.ux_toggle)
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
        orbit = PowerOrbit(context)
        powerControl.addView(orbit, FrameLayout.LayoutParams(-1,-1))
        powerIcon = ImageView(context).apply {
            setImageResource(R.drawable.ic_mobile_power)
            imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context))
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        val shortWindow = resources.configuration.screenHeightDp < 360
        val iconSize = dp(if (shortWindow) 48 else 76)
        powerControl.addView(powerIcon, FrameLayout.LayoutParams(iconSize, iconSize, Gravity.CENTER))
        MobileFeedback.apply(powerControl, circle = true)
        val trafficSummary = LinearLayout(context).apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), dp(7), dp(10), dp(7))

            // Keep the live metric labels and values available to accessibility services.
        }
        fun trafficMetric(title: String, accent: Int, assign: (TextView) -> Unit): View {
            return LinearLayout(context).apply {
                orientation = if (stacked) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                ViewCompat.setScreenReaderFocusable(this, true)
                addView(TextView(context).apply {
                    text = title; textSize = 16f; letterSpacing = .01f; gravity = Gravity.CENTER
                    setTextColor(accent); setTypeface(typeface, Typeface.BOLD)
                    if (stacked) gravity = Gravity.START
                }, if (stacked) LinearLayout.LayoutParams(0, -2, 1f) else LinearLayout.LayoutParams(-2, -2))
                TextView(context).also { value ->
                    value.textSize = 15f; value.gravity = Gravity.CENTER; value.maxLines = 1
                    value.ellipsize = android.text.TextUtils.TruncateAt.END
                    value.setTextColor(MobilePalette.text); value.setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                    value.setPadding(0, dp(3), 0, 0)
                    assign(value)
                    if (stacked) {
                        value.gravity = Gravity.END
                        value.maxLines = Int.MAX_VALUE
                        value.ellipsize = null
                    } else androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(value, 10, 23, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    addView(value, if (stacked) LinearLayout.LayoutParams(0, -2, 1f) else LinearLayout.LayoutParams(-1, dp(32)))
                }
            }
        }
        fun metric(title: String, tint: Int, assign: (TextView) -> Unit) {
            if (trafficSummary.childCount > 0) trafficSummary.addView(View(context).apply {
                setBackgroundColor(lineColor)
            }, if (stacked) LinearLayout.LayoutParams(-1,dp(1)).apply { setMargins(0,dp(6),0,dp(6)) } else LinearLayout.LayoutParams(dp(1),dp(32)))
            trafficSummary.addView(trafficMetric(title,tint,assign), if (stacked) LinearLayout.LayoutParams(-1,-2) else LinearLayout.LayoutParams(0,-2,1f))
        }
        metric(getString(R.string.ux_download), if (MobilePalette.light) green else PowerOrbit.Mode.WDTT.color) { trafficText = it }
        metric(getString(R.string.ux_upload), if (MobilePalette.light) 0xff6945ab.toInt() else PowerOrbit.Mode.MRTT.color) { upload = it }
        metric(getString(R.string.ux_session), MobilePalette.muted) { sessionTrafficText = it }
        val size = if (shortWindow) dp((resources.configuration.screenHeightDp - 172).coerceIn(88, 136))
            else dp((resources.configuration.screenHeightDp * .333f).toInt().coerceIn(164, minOf(310, resources.configuration.screenWidthDp.coerceAtLeast(192) - 28)))
        connectCard.addView(powerControl,LinearLayout.LayoutParams(size,size))
        powerCaption = TextView(context).apply {
            setPadding(0,dp(3),0,0)
            text = getString(R.string.ux_disconnected); textSize = 37f; gravity = Gravity.CENTER
            setTextColor(MobilePalette.text); setTypeface(typeface, Typeface.BOLD)
        }
        connectCard.addView(powerCaption)
        elapsed = TextView(context).apply {
            text = ""; textSize = 20f; gravity = Gravity.CENTER; setTextColor(MobilePalette.muted)
            setPadding(0, dp(4), 0, 0)
        }
        connectCard.addView(elapsed)
        column.addView(connectCard, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
        var accountCard: View? = null
        if (BuildConfig.BUILD_TYPE == "client") {
            val vkCard = LinearLayout(context).apply {
                orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(12))
                background = roundedOutline(18)
                isClickable = true; isFocusable = true
                ViewCompat.setScreenReaderFocusable(this, true)
                setOnClickListener {
                    val intent = Intent(requireContext(), VkRelayActivity::class.java)
                    if (!vkAccountReadyForSettings) intent.putExtra("login", true)
                    startActivity(intent)
                }
                MobileFeedback.apply(this)
            }
            vkCard.addView(ImageView(context).apply {
                avatar = this
                if (stacked) visibility = View.GONE
                setImageResource(R.drawable.ic_mobile_vk)
                imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context))
                contentDescription = null
            }, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(12) })
            val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            vkAccountTitle = TextView(context).apply {
                text = getString(R.string.ux_vk); textSize = 14f; setTextColor(MobilePalette.text)
                setTypeface(typeface, Typeface.BOLD)
            }
            labels.addView(vkAccountTitle)
            vkAccountSummary = TextView(context).apply {
                text = getString(R.string.ux_vk_optional); textSize = 11f
                setTextColor(MobilePalette.muted)
                setPadding(0, dp(3), 0, 0)
            }
            labels.addView(vkAccountSummary)
            vkCard.addView(labels, if (stacked) LinearLayout.LayoutParams(-1,-2) else LinearLayout.LayoutParams(0, -2, 1f))
            vkAccountAction = TextView(context).apply {
                text = getString(R.string.ux_vk_login); textSize = 12f; setTextColor(green)
                setTypeface(typeface, Typeface.BOLD)
            }
            vkCard.addView(vkAccountAction)
            accountCard = vkCard
        }

        val connection = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(16), dp(19), dp(16), dp(18))
            background = connectionSurface()
            isClickable = true; isFocusable = true
            setOnClickListener {
                val selectorId = AutoSelectorClient.status.value.selectorId
                if (selectorId > 0) startActivity(AutoSelectorStatusActivity.intent(requireContext(), selectorId))
                else (requireActivity() as MainActivity).selectPrimary(R.id.nav_mobile_servers)
            }
        }
        val connectionTop = LinearLayout(context).apply {
            orientation = if (stacked) LinearLayout.VERTICAL else LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        networkIcon = ImageView(context).apply {
            if (stacked) visibility = View.GONE
            background = GradientDrawable(GradientDrawable.Orientation.TL_BR,
                intArrayOf(0xff00cfcf.toInt(),0xff007586.toInt())).apply { cornerRadius = dp(13).toFloat() }
            setPadding(dp(9),dp(9),dp(9),dp(9))
            imageTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        }
        connectionTop.addView(networkIcon,LinearLayout.LayoutParams(dp(46),dp(46)).apply { marginEnd = dp(12) })
        val labels = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
        network = TextView(context).apply {
            textSize = 24f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(MobilePalette.text)
        }
        labels.addView(network)
        selectedServer = TextView(context).apply {
            textSize = 18f
            setTextColor(MobilePalette.muted)
            maxLines = if (stacked) 3 else 1
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        labels.addView(selectedServer)
        connectionTop.addView(labels, if (stacked) LinearLayout.LayoutParams(-1,-2) else LinearLayout.LayoutParams(0,-2,1f))
        ping = TextView(context).apply {
            textSize = 17f
            setPadding(dp(5),0,0,0)
            compoundDrawablePadding = dp(3)
            setCompoundDrawablesWithIntrinsicBounds(R.drawable.ic_dashboard_bars,0,0,0)
        }
        connectionTop.addView(ping)
        connectionTop.addView(TextView(context).apply {
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            if (stacked) visibility = View.GONE
            text = "  ›"; textSize = 26f; setTextColor(MobilePalette.muted)
        })
        connection.addView(connectionTop)
        switchText = TextView(context).apply {
            textSize = 14f
            setTextColor(MobilePalette.muted)
            setPadding(0,dp(5),0,0)
        }
        connection.addView(switchText)
        chart = RateChart(context)
        connection.addView(chart,LinearLayout.LayoutParams(-1,dp(14)))
        connection.addView(View(context).apply { setBackgroundColor(lineColor) },LinearLayout.LayoutParams(-1,dp(1)))
        trafficSummary.setPadding(0,dp(10),0,0)
        connection.addView(trafficSummary)
        column.addView(connection, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(12) })

        val quick = LinearLayout(context).apply { if (stacked) orientation = LinearLayout.VERTICAL }
        fun shortcut(title: String, detail: String, icon: Int, tint: Int, action: () -> Unit): TextView {
            val card = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(11),dp(12),dp(7),dp(12))
                background = roundedOutline(17)
                setOnClickListener { action() }
                MobileFeedback.apply(this)
            }
            card.addView(ImageView(context).apply {
                setImageResource(icon)
                imageTintList = android.content.res.ColorStateList.valueOf(tint)
            },LinearLayout.LayoutParams(dp(27),dp(27)).apply { marginEnd = dp(7) })
            val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            texts.addView(TextView(context).apply {
                text = title
                setTextColor(MobilePalette.text)
                setTypeface(typeface,Typeface.BOLD)
                if (stacked) textSize = 16f else {
                    maxLines = 1
                    androidx.core.widget.TextViewCompat.setAutoSizeTextTypeUniformWithConfiguration(this, 10, 18, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                }
            }, LinearLayout.LayoutParams(-1,if (stacked) -2 else dp(24)))
            val value = TextView(context).apply {
                text = detail
                setTextColor(MobilePalette.muted)
                textSize = 16f
                if (!stacked) maxLines = 2
            }
            texts.addView(value)
            card.addView(texts,LinearLayout.LayoutParams(0,-2,1f))
            quick.addView(card, if (stacked) LinearLayout.LayoutParams(-1,-2).apply {
                if (quick.childCount > 0) topMargin = dp(10)
            } else LinearLayout.LayoutParams(0,-1,1f).apply { if (quick.childCount > 0) marginStart = dp(10) })
            return value
        }
        if (BuildConfig.BUILD_TYPE == "client") {
            availableValue = shortcut(getString(R.string.ux_servers),getString(R.string.ux_select),R.drawable.ic_mobile_globe,green) {
                (requireActivity() as MainActivity).selectPrimary(R.id.nav_mobile_servers)
            }
        } else {
            routingValue = shortcut(getString(R.string.ux_routing),getString(R.string.ux_rule_based),R.drawable.ic_mobile_route,PowerOrbit.Mode.MRTT.color) {
                (requireActivity() as MainActivity).selectPrimary(R.id.nav_route)
            }
        }
        shortcut(getString(R.string.ux_diagnostics),getString(R.string.ux_check),R.drawable.ic_dashboard_pulse,MobilePalette.accent(context)) {
            showConnectionDiagnostics()
        }
        quick.minimumHeight = dp(80)
        column.addView(quick,LinearLayout.LayoutParams(-1,-2).apply { bottomMargin = dp(10) })
        accountCard?.let { column.addView(it,LinearLayout.LayoutParams(-1,-2)) }
        val more = FrameLayout(context).apply {
            addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_mobile_chevron)
            rotation = 90f
            scaleType = ImageView.ScaleType.CENTER
            imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.muted)
            },FrameLayout.LayoutParams(dp(32),dp(32),Gravity.CENTER))
            contentDescription = getString(R.string.ux_additional)
            setOnClickListener { scroll.smoothScrollTo(0, column.height) }
        }
        column.addView(more,LinearLayout.LayoutParams(-1,dp(48)).apply { gravity = Gravity.CENTER_HORIZONTAL })
        // Recalculate after layout so changing the gap cannot be swallowed by the current measure pass.
        fun alignExtras() {
            scroll.post {
                if (!scroll.isAttachedToWindow) return@post
                val nav = activity?.findViewById<View>(R.id.bottom_navigation) ?: return@post
                val xy = IntArray(2)
                nav.getLocationInWindow(xy)
                val navTop = xy[1]
                scroll.getLocationInWindow(xy)
                val bottom = minOf(navTop - xy[1],scroll.height) - scroll.paddingTop
                val space = (bottom - more.top).coerceIn(dp(48),dp(160))
                if (more.layoutParams.height != space) more.layoutParams = LinearLayout.LayoutParams(-1,space).apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                }
            }
        }
        scroll.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> alignExtras() }
        more.addOnLayoutChangeListener { _, _, top, _, _, _, oldTop, _, _ -> if (oldTop != top) alignExtras() }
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
            column.addView(emergencyRouteButton, LinearLayout.LayoutParams(-1, -2))
            updateEmergencyRouteButton()
        }

        val compactSettings = LinearLayout(context).apply { if (stacked) orientation = LinearLayout.VERTICAL }
        compactSettings.addView(summaryCard(getString(R.string.ux_apps), getString(R.string.ux_setup)) {
            startActivity(Intent(requireContext(), AppManagerActivity::class.java))
        }.also {
            appRoutingCard = it
            it.background = summaryTintSurface(MobilePalette.accent(context), Color.rgb(14, 45, 79), Color.rgb(235, 246, 252))
            appRoutingValue = it.tag as? TextView
        }, if (stacked) LinearLayout.LayoutParams(-1,-2) else LinearLayout.LayoutParams(0, dp(78), 1f).apply { marginEnd = dp(5) })
        compactSettings.addView(summaryCard(getString(R.string.ux_services), getString(R.string.ux_setup)) {
            startActivity(Intent(requireContext(), RussianServicesActivity::class.java))
        }.also {
            it.background = summaryTintSurface(green, Color.rgb(13, 48, 47), Color.rgb(233, 248, 241))
            russianServicesValue = it.tag as? TextView
        }, if (stacked) LinearLayout.LayoutParams(-1,-2).apply { topMargin = dp(10) } else LinearLayout.LayoutParams(0, dp(78), 1f).apply { marginStart = dp(5) })
        column.addView(compactSettings, LinearLayout.LayoutParams(-1, if (stacked) -2 else dp(78)).apply { topMargin = dp(10) })

        val support = LinearLayout(context).apply {
            minimumHeight = dp(48)
            contentDescription = getString(R.string.ux_support)
            gravity = Gravity.CENTER; background = roundedOutline(); setPadding(dp(12), dp(11), dp(12), dp(11))
            isClickable = true; isFocusable = true
            setOnClickListener { runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(OnlinesetiLinks.BOT))) } }
        }
        support.addView(TextView(context).apply {
            text = "ⓘ"; textSize = 17f; setTextColor(MobilePalette.accent(context))
        }, LinearLayout.LayoutParams(dp(28), -2))
        support.addView(TextView(context).apply {
            text = getString(R.string.ux_support); textSize = 13f; setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        support.addView(TextView(context).apply { text = "›"; textSize = 22f; setTextColor(MobilePalette.muted) })
        column.addView(support, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(11) })
        return scroll
    }

    private var connectingStatus: NativeConnectionStatus.Snapshot? = null

    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    connectingStatus = if (DataStore.serviceState == BaseService.State.Connecting) {
                        withContext(Dispatchers.IO) { NativeConnectionStatus.read() }
                    } else null
                    updateConnection()
                    delay(900)
                }
            }
        }
        viewLifecycleOwner.lifecycleScope.launch {
            AutoSelectorClient.status.collect { lastStatus = it; updateSelector(it) }
        }
        loadProfileCount()
    }

    override fun onResume() {
        super.onResume(); updateConnection(); updateSelector(AutoSelectorClient.status.value); loadProfileCount(); refreshVkAccountCard()
    }

    private fun updateConnection() {
        val state = DataStore.serviceState
        val connected = state.connected
        updateProfile(connected)
        val available = UpdateAvailability.isAvailable() || UpdateManager.state.value is UpdateManager.State.Available
        updateDot?.visibility = if (available) View.VISIBLE else View.GONE
        (updateDot?.parent as? View)?.contentDescription = if (available) getString(R.string.ux_more_update) else getString(R.string.ux_more_settings)
        val cm = requireContext().getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.getNetworkCapabilities(cm.activeNetwork)
        MobileProbeNetwork.sample(requireContext())
        offline = caps == null || (state.started && DataStore.waitingForPhysicalNetwork)
        val kind = when {
            caps == null || offline -> getString(R.string.ux_no_network)
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> getString(R.string.ux_mobile)
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "Ethernet"
            else -> getString(R.string.ux_network)
        }
        if (network?.text != kind) {
            network?.text = kind
            networkIcon?.setImageResource(if (kind == getString(R.string.ux_mobile)) R.drawable.ic_dashboard_bars else R.drawable.ic_mobile_globe)
            if (kind != getString(R.string.ux_no_network)) {
                if (priorNetwork.isNotEmpty() && priorNetwork != kind && DataStore.serviceState.started) networkChangeAt = SystemClock.elapsedRealtime()
                priorNetwork = kind
            }
        }
        val canToggle = canToggleVpn(state, offline)
        powerFrame?.isEnabled = canToggle
        powerFrame?.alpha = if (canToggle) 1f else .55f
        powerFrame?.contentDescription = when (state) {
            BaseService.State.Connected -> getString(R.string.ux_off)
            BaseService.State.Connecting -> getString(R.string.ux_connecting)
            BaseService.State.Stopping -> getString(R.string.ux_stopping)
            else -> if (offline) getString(R.string.ux_on) + ". " + getString(R.string.ux_offline_hint) else getString(R.string.ux_on)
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
        target.text = formatRate(if (connected) snapshot.rxRate else 0)
        upload?.text = formatRate(if (connected) snapshot.txRate else 0)
        sessionTrafficText?.text = if (connected) Formatter.formatShortFileSize(requireContext(),snapshot.txTotal + snapshot.rxTotal) else "—"
        chart?.visibility = if (connected) View.VISIBLE else View.INVISIBLE
        chart?.sample(if (connected) snapshot.rxRate + snapshot.txRate else null)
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
            ?: manualServerName.takeIf { active && !selector.active && it.isNotBlank() }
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
            if (active && selector.active) selector.comparisonSummary(System.currentTimeMillis())?.let { appendLine(it) }
            if (active && !selector.suspended && selector.mobileReport.isNotBlank()) appendLine(selector.mobileReport)
            appendLine("Работает: $uptime")
            if (receivingTraffic(active, traffic.rxRate.toLong())) appendLine("Идёт приём данных")
            appendLine("Скорость: ↑ ${formatRate(if (active) traffic.txRate else 0)}  ↓ ${formatRate(if (active) traffic.rxRate else 0)}")
            append("За сессию: ↑ ${Formatter.formatFileSize(context, if (active) traffic.txTotal else 0)}  ↓ ${Formatter.formatFileSize(context, if (active) traffic.rxTotal else 0)}")
            if (selector.switchHistory.isNotEmpty()) {
                append("\n\nПереключения за сеанс\n")
                append(selector.switchHistory.asReversed().joinToString("\n"))
            } else if (selector.lastSwitchMs > 0) appendLine("\nПоследнее переключение: ${AutoSelectorTexts.ago(context, selector.lastSwitchMs)}")
            if (selector.switchHistory.isEmpty() && selector.lastSwitchReason.isNotBlank()) append("Причина переключения: ${AutoSelectorStatus.switchExplanation(selector.lastSwitchReason)}")
            if (error != null) append("\n\nОшибка сервиса: $error")
        }
        if (!isAdded) return@launch
        MobileAlertDialogBuilder(context)
            .setTitle("Диагностика подключения")
            .apply {
                val points = selector.latencyHistory
                if (active && selector.active && !selector.suspended && points.size >= 2) {
                    setView(latencyReport(context, points, report))
                } else setMessage(report)
            }
            .setNeutralButton(if (active) getString(R.string.ux_check) else getString(R.string.ux_on)) { _, _ ->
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
                                    reason.contains("timeout", true) || reason.contains("deadline") ||
                                        reason.contains("тайм-аут", true) -> "Контрольный адрес не ответил вовремя."
                                    reason.contains("socks5", true) && reason.contains("code=5") ->
                                        "Прокси не смог подключиться к контрольному адресу."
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

    private fun latencyReport(ctx: Context, points: List<Int>, report: String): View {
        val max = points.maxOrNull()?.coerceAtLeast(1) ?: 1
        val success = points.filter { it > 0 }
        val range = if (success.isEmpty()) "нет ответов" else "${success.minOrNull()}–$max мс"
        val label = "Средний пинг · $range"
        val summary = "Проверок ${points.size} · сбоев ${points.size - success.size} · новые справа"
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(24), dp(12), dp(24), dp(8))
        }
        fun line(value: String, size: Float, color: Int) = TextView(ctx).apply {
            text = value
            textSize = size
            setTextColor(color)
        }
        column.addView(line(label, 15f, MobilePalette.text).apply { setTypeface(typeface, Typeface.BOLD) })
        val bar = green
        val failure = if (MobilePalette.light) Color.rgb(183, 46, 57) else Color.rgb(255, 116, 121)
        val grid = lineColor
        column.addView(object : View(ctx) {
            private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
            override fun onDraw(canvas: android.graphics.Canvas) {
                val step = width / points.size.toFloat()
                val base = height - dp(6).toFloat()
                paint.color = grid
                canvas.drawLine(0f, base, width.toFloat(), base, paint)
                val half = minOf(step * 0.34f, dp(7).toFloat())
                points.forEachIndexed { index, ms ->
                    val x = step * (index + 0.5f)
                    if (ms == 0) {
                        paint.color = failure
                        canvas.drawCircle(x, base - half, half, paint)
                    } else {
                        paint.color = bar
                        val h = maxOf(dp(4).toFloat(), (base - dp(8)) * ms / max)
                        canvas.drawRoundRect(x - half, base - h, x + half, base, half / 2, half / 2, paint)
                    }
                }
            }
        }, LinearLayout.LayoutParams(-1, dp(64)))
        column.addView(line(summary, 13f, MobilePalette.muted))
        column.addView(line(report, 15f, MobilePalette.text).apply { setPadding(0, dp(16), 0, 0) })
        return ScrollView(ctx).apply { addView(column) }
    }

    private fun formatRate(bytesPerSecond: Long): String =
        getString(R.string.ux_speed, Formatter.formatFileSize(requireContext(), bytesPerSecond))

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

    private fun updateProfile(connected: Boolean) {
        val status = AutoSelectorClient.status.value
        val id = when {
            !connected -> -1L
            status.active -> status.selectedId
            else -> DataStore.selectedProxy
        }
        if (relayProfileId == id) return
        relayProfileId = id
        transport = ""
        if (id <= 0) return
        viewLifecycleOwner.lifecycleScope.launch {
            val profile = withContext(Dispatchers.IO) { SagerDatabase.proxyDao.getById(id) }
            if (relayProfileId != id || !isAdded) return@launch
            transport = profile?.displayType().orEmpty()
            updateSelector(AutoSelectorClient.status.value)
        }
    }

    private fun refreshVkAccountCard() {
        if (BuildConfig.BUILD_TYPE != "client" || vkAccountTitle == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { runCatching { VkRelayAccount.uiInfo() }.getOrNull() } ?: return@launch
            if (!isAdded) return@launch
            vkAccountReadyForSettings = info.linked && info.autoJsTokenReady && !info.needsRelink
            avatar?.apply {
                setImageResource(R.drawable.ic_mobile_vk)
                imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context))
            }
            if (info.linked) launch {
                val bitmap = withContext(Dispatchers.IO) { VkRelayPreferences.loadAvatar() }
                val current = withContext(Dispatchers.IO) { VkRelayAccount.uiInfo() }
                if (bitmap != null && isAdded && current == info) avatar?.apply {
                    imageTintList = null
                    setImageDrawable(androidx.core.graphics.drawable.RoundedBitmapDrawableFactory.create(resources,bitmap).apply { isCircular = true })
                }
            }
            vkAccountTitle?.text = when {
                info.linked && info.autoJsTokenReady && !info.needsRelink -> getString(R.string.ux_vk_linked, info.displayName)
                info.linked -> getString(R.string.ux_vk_confirm)
                else -> getString(R.string.ux_vk)
            }
            vkAccountAction?.text = when {
                vkAccountReadyForSettings -> getString(R.string.ux_vk_settings)
                info.linked -> getString(R.string.ux_vk_verify)
                else -> getString(R.string.ux_vk_login)
            }
            vkAccountSummary?.text = when {
                info.linked && info.autoJsTokenReady && !info.needsRelink -> getString(R.string.ux_vk_ready)
                info.linked -> getString(R.string.ux_vk_needed)
                else -> getString(R.string.ux_vk_optional)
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
        val state = DataStore.serviceState
        val connected = state.connected
        val auto = connected && value.active
        val missing = auto && value.membersTotal > 0 && value.membersProbed >= value.membersTotal && value.membersAlive == 0
        val recovering = (state == BaseService.State.Connecting && DataStore.waitingForPhysicalNetwork) || (auto && value.suspended)
        val waiting = auto && value.membersQualified == 0
        val mode = when {
            recovering -> PowerOrbit.Mode.RECOVER
            missing -> PowerOrbit.Mode.FAILED
            waiting || state == BaseService.State.Connecting -> PowerOrbit.Mode.START
            !connected -> PowerOrbit.Mode.OFF
            transport.contains("mrtt",true) -> PowerOrbit.Mode.MRTT
            transport.contains("wdtt",true) -> PowerOrbit.Mode.WDTT
            else -> PowerOrbit.Mode.ON
        }
        orbit?.mode = mode
        powerIcon?.imageTintList = android.content.res.ColorStateList.valueOf(if (mode == PowerOrbit.Mode.OFF) 0xffc7daee.toInt() else Color.WHITE)
        powerCaption?.text = when {
            recovering -> getString(R.string.ux_waiting)
            missing -> getString(R.string.ux_no_nodes)
            waiting -> getString(R.string.ux_checking)
            connected -> getString(R.string.ux_connected)
            state == BaseService.State.Connecting -> getString(R.string.ux_connecting_now)
            state == BaseService.State.Stopping -> getString(R.string.ux_disconnecting_now)
            else -> getString(R.string.ux_disconnected)
        }
        val now = SystemClock.elapsedRealtime()
        val duration = formatElapsed((now - DataStore.mobileConnectedAt).coerceAtLeast(0) / 1000)
        elapsed?.text = when {
            recovering -> getString(R.string.ux_restore_connection)
            state == BaseService.State.Connecting && !auto ->
                connectionProgress(connectingStatus, DataStore.selectedProxy)
            connected -> "●  " + transport.ifBlank { "VPN" } + if (DataStore.mobileConnectedAt > 0) "  ·  $duration" else ""
            state.started || state == BaseService.State.Stopping -> getString(R.string.ux_wait)
            offline -> getString(R.string.ux_offline_hint)
            else -> getString(R.string.ux_tap)
        }
        elapsed?.setTextColor(if (MobilePalette.light || !connected) MobilePalette.muted else mode.color)
        val activeId = if (auto) value.selectedId else DataStore.selectedProxy
        val probe = if (!connected || recovering || activeId <= 0) ProbeDisplay(0) else
            ProfileLatency(connected, value, app.qthrone.mobile.ui.test.TestSessionClient.state.value, MobileProbeNetwork.sample(requireContext()))
                .display(activeId, 0)
        val ms = probe.ms
        ping?.text = probe.label
        ping?.contentDescription = if (ms <= 0) probe.detail else if (auto) "Средний пинг $ms мс" else "Последняя проверка $ms мс"
        ping?.setTextColor(if (ms == 0) MobilePalette.muted else app.qthrone.mobile.database.ProxyEntity(latency = ms).latencyColor())
        if (!connected || auto) profileRefreshKey = Long.MIN_VALUE
        ping?.apply {
            visibility = if (connected && !recovering) View.VISIBLE else View.GONE
            androidx.core.widget.TextViewCompat.setCompoundDrawableTintList(this, android.content.res.ColorStateList.valueOf(currentTextColor))
        }
        switchText?.visibility = if (connected && (recovering || networkChangeAt > 0 && now - networkChangeAt < 15000 ||
            auto)) View.VISIBLE else View.GONE
        if (auto) {
            selectedServer?.text = value.selectedName.ifBlank { getString(R.string.ux_choosing) }
            val reason = when (value.lastSwitchReason.lowercase()) {
                "stable wi-fi latency" -> getString(R.string.ux_latency)
                "mobile latency policy" -> getString(R.string.ux_cellular)
                "failover succeeded" -> getString(R.string.ux_fallback)
                "initial" -> getString(R.string.ux_auto)
                "best available" -> getString(R.string.ux_best)
                "fallback: no qualified member" -> getString(R.string.ux_no_checked)
                else -> if (value.lastSwitchMs > 0) getString(R.string.ux_switched, AutoSelectorTexts.ago(requireContext(), value.lastSwitchMs)) else getString(R.string.ux_auto)
            }
            switchText?.text = when {
                value.suspended -> getString(R.string.ux_waiting)
                value.pinnedId > 0 -> getString(R.string.ux_manual)
                value.balance -> getString(R.string.ux_balance)
                networkChangeAt > 0 && now - networkChangeAt < 15000 -> getString(R.string.ux_changed, network?.text)
                else -> getString(R.string.ux_why, reason, value.membersAlive, value.membersTotal)
            }
            if (value.membersTotal > 0) availableValue?.text = getString(R.string.ux_count, value.membersAlive, value.membersTotal)
        } else if (connected) {
            switchText?.text = when {
                networkChangeAt > 0 && now - networkChangeAt < 15000 -> getString(R.string.ux_changed, network?.text)
                mode == PowerOrbit.Mode.WDTT && network?.text == getString(R.string.ux_mobile) -> getString(R.string.ux_priority)
                else -> getString(R.string.ux_hold)
            }
            val key = DataStore.selectedProxy
            if (profileRefreshKey != key) {
                profileRefreshKey = key
                manualServerName = ""
                selectedServer?.text = getString(R.string.ux_current)
                viewLifecycleOwner.lifecycleScope.launch {
                    val profile = withContext(Dispatchers.IO) { SagerDatabase.proxyDao.getById(key) }
                    if (profileRefreshKey == key && DataStore.serviceState.connected &&
                        DataStore.selectedProxy == key && !AutoSelectorClient.status.value.active
                    ) {
                        manualServerName = profile?.displayName() ?: getString(R.string.ux_current)
                        selectedServer?.text = manualServerName
                    }
                }
            } else if (manualServerName.isNotBlank()) {
                selectedServer?.text = if (mode == PowerOrbit.Mode.WDTT && network?.text == getString(R.string.ux_mobile))
                    getString(R.string.ux_priority_plus) else manualServerName
            }
        } else {
            selectedServer?.text = getString(R.string.ux_choose)
            switchText?.text = getString(R.string.ux_server_detail)
        }
    }

    private fun loadProfileCount() {
        if (!isAdded || availableValue == null) return
        viewLifecycleOwner.lifecycleScope.launch {
            val count = withContext(Dispatchers.IO) { SagerDatabase.proxyDao.getAll().size }
            val status = AutoSelectorClient.status.value
            availableValue?.text = if (status.active && status.membersTotal > 0) getString(R.string.ux_count, status.membersAlive, status.membersTotal) else getString(R.string.ux_profiles, count)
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
                route == null -> getString(R.string.ux_setup)
                route.second -> getString(R.string.ux_rule_based)
                route.first == app.qthrone.mobile.route.OutboundIds.DIRECT -> getString(R.string.ux_direct)
                route.first == app.qthrone.mobile.route.OutboundIds.BLOCK -> getString(R.string.ux_block)
                route.first == app.qthrone.mobile.route.OutboundIds.WARP_BYPASS -> getString(R.string.ux_warp)
                else -> getString(R.string.ux_proxy)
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
            appRoutingValue?.text = getString(R.string.ux_all)
            appRoutingCard?.contentDescription = getString(R.string.ux_apps_hint)
        }
    }

    private fun updateRussianServicesSummary() {
        val apps = DataStore.russianAppsDirect
        val sites = DataStore.russianSitesCellularDirect
        russianServicesValue?.text = when {
            apps && sites -> "Приложения + сайты"
            apps -> "Приложения"
            sites -> "Сайты · мобильная сеть"
            else -> getString(R.string.ux_unconfigured)
        }
    }

    private fun formatElapsed(seconds: Long): String {
        val hours = seconds / 3600
        val minutes = seconds / 60 % 60
        val remainder = seconds % 60
        return "%02d:%02d:%02d".format(hours, minutes, remainder)
    }

    private fun summaryCard(title: String, initial: String, callback: () -> Unit) = LinearLayout(requireContext()).apply {
        orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER_VERTICAL
        setPadding(dp(12), dp(9), dp(10), dp(8)); background = roundedOutline(17)
        isClickable = true; isFocusable = true; setOnClickListener { callback() }
        addView(TextView(requireContext()).apply {
            text = title; textSize = if (stacked) 12f else 9f; letterSpacing = .05f; setTextColor(MobilePalette.muted)
            setTypeface(typeface, Typeface.BOLD); if (!stacked) maxLines = 1
        })
        val value = TextView(requireContext()).apply {
            text = initial; textSize = 13f; setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD)
            if (!stacked) { maxLines = 1; ellipsize = android.text.TextUtils.TruncateAt.END }
            setPadding(0, dp(5), 0, 0)
        }
        addView(value); tag = value
    }

    private fun rounded(color: Int, radius: Int) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(radius).toFloat()
    }
    private fun roundedOutline(radius: Int = 15) = GradientDrawable().apply {
        setColor(if (MobilePalette.light) MobilePalette.surface else Color.rgb(10, 30, 55))
        cornerRadius = dp(radius).toFloat(); setStroke(dp(1), lineColor)
    }
    private fun summaryTintSurface(tint: Int, darkFill: Int, lightFill: Int) = GradientDrawable().apply {
        setColor(if (MobilePalette.light) lightFill else darkFill)
        cornerRadius = dp(17).toFloat()
        setStroke(dp(1), Color.argb(150, Color.red(tint), Color.green(tint), Color.blue(tint)))
    }
    private fun connectionSurface() = GradientDrawable(GradientDrawable.Orientation.TL_BR,
        if (MobilePalette.light) intArrayOf(Color.rgb(237, 248, 245), Color.rgb(230, 243, 241))
        else intArrayOf(Color.rgb(16, 49, 80), Color.rgb(5, 23, 45))).apply {
        cornerRadius = dp(21).toFloat(); setStroke(dp(1), if (MobilePalette.light) Color.rgb(133, 197, 173) else Color.rgb(48, 101, 144))
    }
    override fun onDestroyView() {
        profileRefreshKey = Long.MIN_VALUE
        relayProfileId = Long.MIN_VALUE
        orbit = null; chart = null; avatar = null; network = null; ping = null; updateDot = null
        powerFrame = null; powerIcon = null; powerCaption = null
        connectingStatus = null
        trafficText = null; sessionTrafficText = null; upload = null; elapsed = null
        selectedServer = null; networkIcon = null; switchText = null
        availableValue = null; routingValue = null; appRoutingValue = null; appRoutingCard = null
        emergencyRouteButton = null; russianServicesValue = null
        vkAccountTitle = null; vkAccountSummary = null; vkAccountAction = null
        vkAccountReadyForSettings = false
        super.onDestroyView()
    }
}

internal fun canToggleVpn(state: BaseService.State, offline: Boolean): Boolean = when (state) {
    BaseService.State.Connected, BaseService.State.Connecting -> true
    BaseService.State.Stopping -> false
    BaseService.State.Idle, BaseService.State.Stopped -> !offline
}
