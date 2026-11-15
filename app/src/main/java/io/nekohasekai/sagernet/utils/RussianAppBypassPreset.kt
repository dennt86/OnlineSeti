package app.qthrone.mobile.utils

/** Exact Android package IDs that should use the physical network when app bypass is configured. */
internal object RussianAppBypassPreset {
    val packages = """
        ru.rostel ru.gosuslugi.goskey ru.gosuslugi.dom com.avito.android
        com.vkontakte.android com.vk.im com.vk.vkvideo com.vk.music com.vk.calls
        ru.yandex.searchplugin ru.yandex.yandexmaps ru.yandex.yandexnavi ru.yandex.taxi
        ru.yandex.music ru.kinopoisk ru.beru.android ru.foodfox.client com.yandex.lavka
        ru.yandex.mail ru.yandex.disk ru.yandex.metro com.yandex.iot
        com.idamob.tinkoff.android ru.alfabank.mobile.android ru.vtb24.mobilebanking.android
        ru.gazprombank.android.mobilebank.home ru.psbank.mobile com.rshb.dbo ru.sovcomcard.halva.v1
        ru.mkb.mobile ru.letobank.Prometheus ru.bankuralsib.mb.android ru.akbars.mobile
        ru.ozon.app.android ru.ozon.fintech.finance com.wildberries.ru ru.wildberries.bank
        ru.mail.mailapp ru.mail.cloud ru.dublgis.dgismobile ru.rutube.app ru.vk.store
        ru.oneme.app com.bitrix24.android
        ru.mts.mymts ru.megafon.mlk ru.beeline.services ru.tele2.mytele2 ru.rt.lk
        com.octopod.russianpost com.logistic.sdek ru.rzd.pass com.tutu.ru
        ru.cian.main com.domclick.mortgage ru.drom ru.auto.ara
        ru.litres.android ru.instamart ru.sbcs.store ru.pyaterochka.app ru.tander.magnit com.icemobile.lenta.prod
    """.trimIndent().split(Regex("\\s+")).toSet()

    fun installed(installedPackages: Set<String>): Set<String> = packages.intersect(installedPackages)

    fun initialSelection(
        existing: List<String>,
        initialized: Boolean,
        bypassMode: Boolean,
        installedPackages: Set<String>,
    ): List<String> = when {
        !bypassMode || initialized || existing.isNotEmpty() -> existing
        else -> installed(installedPackages).sorted()
    }
}
