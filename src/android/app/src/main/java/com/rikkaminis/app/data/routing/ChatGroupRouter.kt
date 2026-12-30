package com.rikkaminis.app.data.routing

import android.content.Context
import android.content.SharedPreferences

/** Shared across chat VMs. Persist only entry IDs and cooldown metadata, never
 * the provider error body, account details, API key or conversational data. */
internal object ChatGroupRouter {
    @Volatile private var shared: GroupRouter? = null

    fun get(context: Context): GroupRouter = shared ?: synchronized(this) {
        shared ?: GroupRouter().also { router ->
            val prefs = context.applicationContext.getSharedPreferences("chat_provider_cooldowns", Context.MODE_PRIVATE)
            router.attachCooldownStore(Preferences(prefs))
            shared = router
        }
    }

    private class Preferences(private val prefs: SharedPreferences) : GroupRouter.CooldownStore {
        override fun read(): Map<String, MemberHealth.Cooling> = buildMap {
            for ((id, raw) in prefs.all) {
                val parts = (raw as? String)?.split('|') ?: continue
                if (parts.size != 3) continue
                val deadline = parts[0].toLongOrNull() ?: continue
                put(id, MemberHealth.Cooling(deadline, parts[1] == "1", parts[2] == "1"))
            }
        }

        override fun saveCooldown(id: String, cooling: MemberHealth.Cooling?) {
            if (cooling == null) prefs.edit().remove(id).apply()
            else {
                val directed = if (cooling.providerDirected) 1 else 0
                val quota = if (cooling.quotaExhausted) 1 else 0
                // Provider failures are handled on the run's IO coroutine.
                // Commit before scheduling a retry that may outlive this process.
                if (!prefs.edit().putString(id, "${cooling.untilMs}|$directed|$quota").commit()) {
                    android.util.Log.w("ChatGroupRouter", "Cooldown is in memory only")
                }
            }
        }
    }
}
