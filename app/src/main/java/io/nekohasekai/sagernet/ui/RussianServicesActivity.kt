package app.qthrone.mobile.ui

import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import app.qthrone.mobile.R
import app.qthrone.mobile.SagerNet
import app.qthrone.mobile.database.DataStore
import app.qthrone.mobile.database.RouteManager
import app.qthrone.mobile.utils.PackageCache
import app.qthrone.mobile.utils.RussianAppBypassPreset
import app.qthrone.mobile.route.OnlinesetiRouting
import com.google.android.material.switchmaterial.SwitchMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Quick, independent controls for Russian app and site routing. */
class RussianServicesActivity : ThemedActivity() {
    private var appsSwitch: SwitchMaterial? = null
    private var sitesSwitch: SwitchMaterial? = null
    private var appsSummary: TextView? = null
    private var sitesSummary: TextView? = null
    private var editApps: TextView? = null
    private var installedRussianApps: List<String> = emptyList()
    private var stockRussiaRoute = false
    private var loading = true
    private var initialApps = emptySet<String>()

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildContent())
        loadState()
    }

    private fun buildContent(): View {
        val context = this
        val column = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(12), dp(20), dp(24))
            setBackgroundColor(MobilePalette.background)
        }
        val header = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        header.addView(TextView(context).apply {
            text = "‹"; textSize = 32f; gravity = Gravity.CENTER
            setTextColor(MobilePalette.text); isClickable = true; isFocusable = true
            setOnClickListener { finish() }
            contentDescription = "Назад"
        }, LinearLayout.LayoutParams(dp(42), dp(48)))
        header.addView(TextView(context).apply {
            text = "Сервисы России"; textSize = 22f; setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD)
        }, LinearLayout.LayoutParams(0, -2, 1f))
        column.addView(header)
        column.addView(TextView(context).apply {
            text = "Выберите, какие российские сервисы должны обходить VPN. Изменения применяются сразу."
            textSize = 13f; setTextColor(MobilePalette.muted); setPadding(dp(2), dp(4), dp(2), dp(14))
        })

        val appsCard = sectionCard()
        appsSwitch = addSwitchRow(appsCard, "Приложения напрямую", "Банки, магазины и другие приложения из рекомендованного списка.")
        appsSummary = TextView(context).apply {
            textSize = 12f; setTextColor(MobilePalette.muted); setPadding(dp(14), 0, dp(14), dp(4))
        }
        appsCard.addView(appsSummary)
        editApps = TextView(context).apply {
            text = "Выбрать приложения  ›"; textSize = 13f; setTextColor(MobilePalette.accent(context))
            gravity = Gravity.CENTER_VERTICAL; minHeight = dp(48); setPadding(dp(14), dp(4), dp(14), dp(4))
            isClickable = true; isFocusable = true
            setOnClickListener { showAppPicker() }
        }
        appsCard.addView(editApps)
        column.addView(appsCard, cardParams())

        val sitesCard = sectionCard()
        sitesSwitch = addSwitchRow(sitesCard, "Российские сайты напрямую в мобильной сети", "По Wi‑Fi российские сайты уже идут напрямую. В мобильной сети включайте этот режим, если оператор пропускает такие подключения.")
        sitesSummary = TextView(context).apply {
            textSize = 12f; setTextColor(MobilePalette.muted); setPadding(dp(14), 0, dp(14), dp(12))
        }
        sitesCard.addView(sitesSummary)
        column.addView(sitesCard, cardParams(top = 10))

        column.addView(TextView(context).apply {
            text = "Если оператор ограничивает доступ разрешёнными адресами, прямой маршрут может не сработать. Переключатель сайтов можно выключить в любой момент."
            textSize = 11f; setTextColor(MobilePalette.muted); setPadding(dp(4), dp(14), dp(4), 0)
        })
        return ScrollView(context).apply {
            isFillViewport = true
            addView(column, android.view.ViewGroup.LayoutParams(-1, -2))
        }
    }

    private fun sectionCard() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            setColor(if (MobilePalette.light) MobilePalette.surface else Color.rgb(12, 34, 64))
            cornerRadius = dp(18).toFloat()
            setStroke(dp(1), if (MobilePalette.light) Color.rgb(205, 216, 225) else Color.rgb(36, 71, 109))
        }
    }

    private fun addSwitchRow(card: LinearLayout, title: String, detail: String): SwitchMaterial {
        val row = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(14), dp(12), dp(14), dp(7))
        }
        val copy = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        copy.addView(TextView(this).apply {
            text = title; textSize = 14f; setTextColor(MobilePalette.text)
            setTypeface(typeface, Typeface.BOLD)
        })
        copy.addView(TextView(this).apply {
            text = detail; textSize = 11f; setTextColor(MobilePalette.muted); setPadding(0, dp(4), dp(8), 0)
        })
        row.addView(copy, LinearLayout.LayoutParams(0, -2, 1f))
        val switch = SwitchMaterial(this).apply { isEnabled = false }
        row.addView(switch)
        card.addView(row)
        return switch
    }

    private fun cardParams(top: Int = 0) = LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(top) }

    private fun loadState() {
        lifecycleScope.launch {
            val state = withContext(Dispatchers.IO) {
                val cache = PackageCache.reload()
                val packages = RussianAppBypassPreset.installed(cache.installedApps.keys).sorted()
                val current = runCatching { RouteManager.current() }.getOrNull()
                Triple(packages, current?.let(OnlinesetiRouting::isStockRussiaProfile) == true, current)
            }
            installedRussianApps = state.first
            stockRussiaRoute = state.second
            loading = false

            if (!DataStore.russianAppBypassPackagesInitialized) {
                val existing = DataStore.russianAppBypassPackages.lineSequence().map(String::trim).filter(String::isNotEmpty).toSet()
                val seed = if (existing.isEmpty()) installedRussianApps.toSet() else existing.intersect(installedRussianApps.toSet())
                DataStore.russianAppBypassPackages = seed.sorted().joinToString("\n")
                DataStore.russianAppBypassPackagesInitialized = true
            }
            initialApps = selectedRussianApps()
            bindSwitches()
        }
    }

    private fun selectedRussianApps() = DataStore.russianAppBypassPackages.lineSequence()
        .map(String::trim).filter(String::isNotEmpty).toSet().intersect(installedRussianApps.toSet())

    private fun bindSwitches() {
        appsSummary?.text = "Выбрано ${selectedRussianApps().size} из ${installedRussianApps.size} приложений"
        editApps?.isEnabled = !loading && installedRussianApps.isNotEmpty()
        appsSwitch?.apply {
            setOnCheckedChangeListener(null)
            isChecked = DataStore.russianAppsDirect
            isEnabled = !loading && selectedRussianApps().isNotEmpty()
            setOnCheckedChangeListener { _, checked ->
                if (loading) return@setOnCheckedChangeListener
                DataStore.russianAppsDirect = checked
                applyNow("Маршрут приложений обновлён")
            }
        }
        sitesSummary?.text = if (stockRussiaRoute) {
            "Маршрут для российского трафика по Wi‑Fi остаётся включённым."
        } else {
            "Сейчас выбран пользовательский маршрут. Измените его во вкладке «Маршруты», чтобы включить встроенное правило России."
        }
        sitesSwitch?.apply {
            setOnCheckedChangeListener(null)
            isChecked = DataStore.russianSitesCellularDirect
            isEnabled = stockRussiaRoute
            setOnCheckedChangeListener { _, checked ->
                if (!stockRussiaRoute) return@setOnCheckedChangeListener
                DataStore.russianSitesCellularDirect = checked
                applyNow(if (checked) "Российские сайты будут идти напрямую в мобильной сети" else "Для мобильной сети восстановлен маршрут через VPN")
            }
        }
    }

    private fun showAppPicker() {
        if (loading || installedRussianApps.isEmpty()) return
        val labels = installedRussianApps.map { PackageCache.loadLabel(it) }.toTypedArray()
        val selected = selectedRussianApps().toMutableSet()
        val checked = installedRussianApps.map { it in selected }.toBooleanArray()
        MobileAlertDialogBuilder(this)
            .setTitle("Приложения для прямого доступа")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                if (isChecked) selected.add(installedRussianApps[which]) else selected.remove(installedRussianApps[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton("Сохранить") { _, _ ->
                DataStore.russianAppBypassPackages = selected.sorted().joinToString("\n")
                DataStore.russianAppBypassPackagesInitialized = true
                initialApps = selected
                bindSwitches()
                if (DataStore.russianAppsDirect) applyNow("Список прямых приложений обновлён")
            }
            .show()
    }

    private fun applyNow(message: String) {
        if (DataStore.serviceState.started) SagerNet.reloadService()
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
