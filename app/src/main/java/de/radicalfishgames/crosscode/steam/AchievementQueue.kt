package de.radicalfishgames.crosscode.steam

import android.content.SharedPreferences

// Use Steam's login name, not the editable persona or the device's shared cc.save.
internal class AchievementQueue(private val prefs: SharedPreferences, account: String) {
    private val enabledKey = "achievements.enabled.${account.lowercase()}"
    private val pendingKey = "achievements.pending.${account.lowercase()}"

    var enabled: Boolean
        get() = prefs.getBoolean(enabledKey, false)
        set(value) = synchronized(prefs) {
            val edit = prefs.edit().putBoolean(enabledKey, value)
            if (!value) edit.remove(pendingKey)
            edit.apply()
        }

    private fun pending(): Set<String> = prefs.getStringSet(pendingKey, null).orEmpty()

    fun hasPending(): Boolean = enabled && pending().isNotEmpty()

    fun enqueue(name: String) = synchronized(prefs) {
        if (!enabled || !apiName.matches(name)) return
        val names = pending()
        if (name !in names && names.size < 128) {
            prefs.edit().putStringSet(pendingKey, names + name).apply()
        }
    }

    // Never hold the preferences lock across a network call. New arrivals during a flush survive.
    fun flush(submit: (Set<String>) -> AchievementResult): Boolean {
        val batch = synchronized(prefs) { if (enabled) pending() else emptySet() }
        if (batch.isEmpty()) return true
        val result = submit(batch)
        return synchronized(prefs) {
            val current = pending()
            val remaining = current.filterTo(mutableSetOf()) {
                it !in result.confirmed && it !in result.unsupported
            }
            if (remaining.size != current.size) prefs.edit().putStringSet(pendingKey, remaining).apply()
            remaining.isEmpty()
        }
    }

    private companion object {
        // Bound WebView input. Steam's schema, not this pattern, decides which names can be sent.
        val apiName = Regex("[A-Za-z0-9_-]{1,96}")
    }
}
