package app.qthrone.mobile.update

import app.qthrone.mobile.database.DataStore

/** Durable update state shared by the UI and the background :bg worker. */
object UpdateAvailability {
    fun remember(offer: UpdateChecker.Offer) {
        if (offer.versionCode > 0 && offer.versionCode == DataStore.updateSkippedVersionCode) {
            clear()
            return
        }
        DataStore.updateAvailableVersionCode = offer.versionCode
        DataStore.updateAvailableVersionName = offer.versionName
    }

    fun clear() {
        DataStore.updateAvailableVersionCode = 0
        DataStore.updateAvailableVersionName = ""
    }

    fun isAvailable(): Boolean = DataStore.updateAvailableVersionName.isNotBlank()
}
