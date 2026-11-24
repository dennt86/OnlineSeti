package app.qthrone.mobile.utils

/** Effective per-app filter while the independent Russian-app bypass switch is active. */
internal object RussianServicesPolicy {
    data class AppFilter(val enabled: Boolean, val bypass: Boolean, val packages: List<String>)

    fun appFilter(
        existingEnabled: Boolean,
        existingBypass: Boolean,
        existingPackages: List<String>,
        russianDirectEnabled: Boolean,
        russianPackages: List<String>,
        installedPackages: Set<String>,
    ): AppFilter {
        if (!russianDirectEnabled) return AppFilter(existingEnabled, existingBypass, existingPackages)

        val existingBypassPackages = if (existingEnabled && existingBypass) existingPackages else emptyList()
        return AppFilter(
            enabled = true,
            bypass = true,
            packages = (existingBypassPackages + russianPackages)
                .asSequence().filter { it in installedPackages }.distinct().toList(),
        )
    }
}
