package app.qthrone.mobile.ui

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.content.res.Configuration
import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import app.qthrone.mobile.BuildConfig
import app.qthrone.mobile.R
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.ktx.launchCustomTab
import app.qthrone.mobile.update.UpdateActivity
import app.qthrone.mobile.update.UpdateChecker
import app.qthrone.mobile.update.UpdateAvailability
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** A grouped, easy-to-scan home for secondary app destinations. */
class MobileMoreFragment : ToolbarFragment() {
    private var refreshUpdateEntry: (() -> Unit)? = null
    private fun dp(n: Int) = (n * resources.displayMetrics.density).toInt()

    override fun onDestroyView() {
        refreshUpdateEntry = null
        super.onDestroyView()
    }

    override fun onViewCreated(view: View, state: Bundle?) {
        super.onViewCreated(view, state)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    refreshUpdateEntry?.invoke()
                    delay(15_000)
                }
            }
        }
    }

    override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
        val context = requireContext()
        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(18))
            setBackgroundColor(MobilePalette.background)
        }
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
            val leftInset = if (landscape) bars.left else 0
            val rightInset = if (landscape) bars.right else 0
            view.setPadding(leftInset + dp(20), bars.top + dp(12), rightInset + dp(20), dp(18))
            insets
        }

        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(ImageView(context).apply {
            setImageResource(R.drawable.baseline_arrow_back_24)
            setColorFilter(MobilePalette.text)
            setPadding(dp(10), dp(10), dp(10), dp(10))
            contentDescription = getString(androidx.appcompat.R.string.abc_action_bar_up_description)
            setOnClickListener { parentFragmentManager.popBackStack() }
        }, LinearLayout.LayoutParams(dp(48), dp(48)))
        header.addView(TextView(context).apply {
            androidx.core.view.ViewCompat.setAccessibilityHeading(this, true)
            text = getString(R.string.ux_more)
            textSize = 27f
            setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD)
            setPadding(dp(2), 0, 0, dp(3))
        })
        root.addView(header)
        val tools = TextView(context).apply {
            text = getString(R.string.ux_tools)
            textSize = 14f
            setTextColor(MobilePalette.muted)
            setPadding(dp(2), 0, 0, dp(17))
        }
        val compactHeight = resources.configuration.run { screenHeightDp < 480 * fontScale }
        if (!compactHeight) root.addView(tools)

        val scroll = ScrollView(context).apply { clipToPadding = false }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(10))
        }
        if (compactHeight) content.addView(tools)
        // ScrollView defaults to measuring its child at wrap-content width. Keep the cards
        // stretched across the available content area on narrow phones as well.
        scroll.addView(content, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ))

        fun section(title: String, detail: String? = null) {
            val heading = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(3), dp(8), 0, dp(9))
            }
            heading.addView(TextView(context).apply {
                ViewCompat.setAccessibilityHeading(this, true)
                text = title.uppercase()
                textSize = 11f
                letterSpacing = .1f
                setTextColor(MobilePalette.accent(context))
                setTypeface(typeface, Typeface.BOLD)
            })
            if (detail != null) heading.addView(TextView(context).apply {
                text = detail
                textSize = 12f
                setTextColor(MobilePalette.muted)
                setPadding(0, dp(3), 0, 0)
            })
            content.addView(heading)
        }

        fun entry(
            icon: Int,
            title: String,
            description: String,
            onBound: ((TextView, TextView, LinearLayout) -> Unit)? = null,
            callback: () -> Unit,
        ) {
            val card = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(13), dp(12), dp(12), dp(12))
                background = GradientDrawable().apply {
                    setColor(MobilePalette.surface)
                    cornerRadius = dp(17).toFloat()
                }
                isClickable = true
                androidx.core.view.ViewCompat.setScreenReaderFocusable(this, true)
                isFocusable = true
                setOnClickListener { callback() }

                val iconTile = FrameLayout(context).apply {
                    background = GradientDrawable().apply {
                        setColor(if (MobilePalette.light) android.graphics.Color.rgb(224, 239, 247)
                        else android.graphics.Color.rgb(21, 52, 84))
                        cornerRadius = dp(14).toFloat()
                    }
                    addView(ImageView(context).apply {
                        setImageResource(icon)
                        imageTintList = android.content.res.ColorStateList.valueOf(MobilePalette.accent(context))
                        contentDescription = null
                    }, FrameLayout.LayoutParams(dp(22), dp(22), Gravity.CENTER))
                }
                addView(iconTile, LinearLayout.LayoutParams(dp(46), dp(46)).apply { marginEnd = dp(13) })

                val copy = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
                val titleView = TextView(context).apply {
                    text = title
                    textSize = 15f
                    setTextColor(MobilePalette.text)
                    setTypeface(typeface, Typeface.BOLD)
                }
                val descriptionView = TextView(context).apply {
                    text = description
                    textSize = 12f
                    setTextColor(MobilePalette.muted)
                    setPadding(0, dp(4), 0, 0)
                }
                copy.addView(titleView)
                copy.addView(descriptionView)
                addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
                addView(TextView(context).apply {
                    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                    text = "›"
                    textSize = 23f
                    gravity = Gravity.CENTER
                    setTextColor(MobilePalette.muted)
                    minWidth = dp(23)
                })
            }
            content.addView(card, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(8) })
            onBound?.invoke(card.getChildAt(1).let { (it as LinearLayout).getChildAt(0) as TextView },
                card.getChildAt(1).let { (it as LinearLayout).getChildAt(1) as TextView }, card)
        }

        val host = requireActivity() as MainActivity
        section(
            if (BuildConfig.BUILD_TYPE == "client") getString(R.string.ux_preferences) else getString(R.string.ux_connection),
            if (BuildConfig.BUILD_TYPE == "client") getString(R.string.ux_general) else getString(R.string.ux_network_settings),
        )
        entry(R.drawable.ic_mobile_settings, getString(R.string.ux_settings), getString(R.string.ux_dns)) {
            host.displayFragmentWithId(R.id.nav_settings)
        }
        if (BuildConfig.BUILD_TYPE != "client") {
            entry(R.drawable.ic_mobile_route, getString(R.string.ux_routing), getString(R.string.ux_rules)) {
                host.selectPrimary(R.id.nav_route)
            }
        }

        section(
            if (BuildConfig.BUILD_TYPE == "client") getString(R.string.ux_data) else getString(R.string.ux_diagnostic_data),
            if (BuildConfig.BUILD_TYPE == "client") getString(R.string.ux_save) else getString(R.string.ux_backup_info),
        )
        entry(R.drawable.ic_mobile_backup, getString(R.string.ux_backup), getString(R.string.ux_restore)) {
            host.displayFragmentWithId(R.id.nav_tools)
        }
        if (BuildConfig.BUILD_TYPE != "client") {
            entry(R.drawable.ic_mobile_logs, getString(R.string.ux_logs), getString(R.string.ux_log_info)) {
                host.displayFragmentWithId(R.id.nav_logcat)
            }
        }

        section(getString(R.string.ux_application))
        if (BuildConfig.DEBUG) {
            entry(R.drawable.ic_mobile_info, getString(R.string.ux_lab), getString(R.string.ux_key)) {
                startActivity(android.content.Intent().setClassName(context, "app.qthrone.mobile.ui.MrttDeviceActivity"))
            }
        }
        run {
            val baseTitle = getString(R.string.mobile_update_title)
            val baseDescription = if (BuildConfig.IN_APP_UPDATER) {
                getString(R.string.ux_version, BuildConfig.VERSION_NAME)
            } else {
                getString(R.string.mobile_update_browser_summary)
            }
            entry(
                R.drawable.ic_mobile_refresh,
                baseTitle,
                baseDescription,
                callback = {
                    if (BuildConfig.IN_APP_UPDATER) UpdateActivity.start(requireContext())
                    else requireContext().launchCustomTab(UpdateChecker.RELEASES_PAGE)
                },
                onBound = { titleView, descriptionView, card ->
                val accent = MobilePalette.accent(context)
                fun refresh() {
                    val available = UpdateAvailability.isAvailable()
                    val version = DataStore.updateAvailableVersionName
                    titleView.text = if (available) getString(R.string.mobile_update_available, version) else baseTitle
                    descriptionView.text = if (available) getString(R.string.mobile_update_available_summary)
                    else baseDescription
                    titleView.setTextColor(if (available) accent else MobilePalette.text)
                    card.background = GradientDrawable().apply {
                        setColor(if (available) android.graphics.Color.argb(
                            28, android.graphics.Color.red(accent), android.graphics.Color.green(accent),
                            android.graphics.Color.blue(accent),
                        ) else MobilePalette.surface)
                        cornerRadius = dp(17).toFloat()
                        if (available) setStroke(dp(2), accent)
                    }
                }
                refreshUpdateEntry = ::refresh
                refresh()
                },
            )
        }
        entry(R.drawable.ic_mobile_info, getString(R.string.ux_about), getString(R.string.ux_about_info)) {
            host.displayFragmentWithId(R.id.nav_about)
        }

        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        root.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
        )
        return root
    }
}
