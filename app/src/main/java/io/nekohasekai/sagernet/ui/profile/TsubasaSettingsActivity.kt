package io.nekohasekai.sagernet.ui.profile

import android.os.Bundle
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceFragmentCompat
import io.nekohasekai.sagernet.Key
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.database.DataStore
import io.nekohasekai.sagernet.database.preference.EditTextPreferenceModifiers
import io.nekohasekai.sagernet.fmt.tsubasa.TsubasaBean

class TsubasaSettingsActivity : ProfileSettingsActivity<TsubasaBean>() {

    override fun createEntity() = TsubasaBean()

    override fun TsubasaBean.init() {
        DataStore.profileName = name
        DataStore.serverAddress = serverAddress
        DataStore.serverPort = serverPort
        DataStore.serverPassword = password
        DataStore.profileCacheStore.putBoolean("tsubasaFec", fec)
        DataStore.profileCacheStore.putBoolean("tsubasaObfs", obfs)
        DataStore.profileCacheStore.putString("tsubasaPaths", (paths ?: 4).coerceIn(1, 16).toString())
        DataStore.profileCacheStore.putString("tsubasaExtra", extra)
    }

    override fun TsubasaBean.serialize() {
        name = DataStore.profileName
        serverAddress = DataStore.serverAddress
        serverPort = DataStore.serverPort
        password = DataStore.serverPassword
        fec = DataStore.profileCacheStore.getBoolean("tsubasaFec", true)
        obfs = DataStore.profileCacheStore.getBoolean("tsubasaObfs", false)
        paths = DataStore.profileCacheStore.getString("tsubasaPaths")
            ?.trim()?.toIntOrNull()?.coerceIn(1, 16) ?: 4
        extra = DataStore.profileCacheStore.getString("tsubasaExtra", "") ?: ""
    }

    override fun PreferenceFragmentCompat.createPreferences(
        savedInstanceState: Bundle?,
        rootKey: String?,
    ) {
        addPreferencesFromResource(R.xml.tsubasa_preferences)
        findPreference<EditTextPreference>(Key.SERVER_PORT)!!.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Port)
        }
        findPreference<EditTextPreference>(Key.SERVER_PASSWORD)!!.apply {
            summaryProvider = PasswordSummaryProvider
        }
        findPreference<EditTextPreference>("tsubasaPaths")!!.apply {
            setOnBindEditTextListener(EditTextPreferenceModifiers.Number)
        }
    }
}
