package com.antidoomscroller.data

import android.content.Context
import com.antidoomscroller.model.AppLimit
import com.antidoomscroller.model.CachedGrant
import com.antidoomscroller.model.CachedPolicy
import com.antidoomscroller.model.LocalUsage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Small durable state shared by the UI and the accessibility process boundary
 * (same app process, but the service must keep working if the activity is gone).
 *
 * All usage, policy and grant data is cached here so enforcement continues offline.
 */
class LocalStore(context: Context) {
    private val prefs = context.applicationContext.getSharedPreferences("focus_local_store", Context.MODE_PRIVATE)
    private val lock = Any()

    private val _policy = MutableStateFlow(readPolicy())
    val policy: StateFlow<CachedPolicy?> = _policy.asStateFlow()

    private val _grants = MutableStateFlow(readGrants())
    val grants: StateFlow<List<CachedGrant>> = _grants.asStateFlow()

    private val _usage = MutableStateFlow(readUsage())
    val usage: StateFlow<LocalUsage> = _usage.asStateFlow()

    private val _suspended = MutableStateFlow(prefs.getStringSet(KEY_SUSPENDED, emptySet()).orEmpty().toSet())
    val suspended: StateFlow<Set<String>> = _suspended.asStateFlow()

    @Volatile
    private var lastPersistedSecond: Long = _usage.value.updatedAt / 1000L

    fun setPolicy(policy: CachedPolicy?) {
        synchronized(lock) {
            _policy.value = policy
            prefs.edit().apply {
                if (policy == null) remove(KEY_POLICY) else putString(KEY_POLICY, encodePolicy(policy))
            }.apply()
        }
    }

    fun setGrants(grants: List<CachedGrant>) {
        synchronized(lock) {
            _grants.value = grants
            prefs.edit().putString(KEY_GRANTS, encodeGrants(grants)).apply()
        }
    }

    /**
     * Returns the day bucket that is safe to count into. The bucket only ever moves forward,
     * so moving the device clock backwards cannot re-open a used-up allowance.
     */
    fun ensureDay(dayKey: String): String {
        synchronized(lock) {
            val current = _usage.value
            if (current.dayKey == dayKey) return dayKey
            if (current.dayKey.isEmpty() || dayKey > current.dayKey) {
                _usage.value = LocalUsage(dayKey = dayKey)
                lastPersistedSecond = -1L
                persistUsageLocked()
                return dayKey
            }
            // A backward day change: stay on the later bucket.
            return current.dayKey
        }
    }

    fun addUsage(packageName: String, deltaMs: Long, nowMs: Long) {
        if (deltaMs <= 0L) return
        synchronized(lock) {
            val current = _usage.value
            val updated = current.apps.toMutableMap()
            updated[packageName] = (updated[packageName] ?: 0L) + deltaMs
            _usage.value = current.copy(apps = updated, updatedAt = nowMs)
            val second = nowMs / 1000L
            if (second != lastPersistedSecond) {
                lastPersistedSecond = second
                persistUsageLocked()
            }
        }
    }

    fun flushUsage() {
        synchronized(lock) {
            lastPersistedSecond = _usage.value.updatedAt / 1000L
            persistUsageLocked()
        }
    }

    fun setSuspended(packages: Set<String>) {
        synchronized(lock) {
            if (_suspended.value == packages) return
            _suspended.value = packages
            prefs.edit().putStringSet(KEY_SUSPENDED, packages).apply()
        }
    }

    /** Clears synced policy and grants but keeps usage and pending un-suspension state. */
    fun clearBackendState() {
        synchronized(lock) {
            _policy.value = null
            _grants.value = emptyList()
            prefs.edit().remove(KEY_POLICY).remove(KEY_GRANTS).apply()
        }
    }

    fun resetForDemo() {
        synchronized(lock) {
            _policy.value = null
            _grants.value = emptyList()
            _usage.value = LocalUsage()
            lastPersistedSecond = -1L
            prefs.edit()
                .remove(KEY_POLICY)
                .remove(KEY_GRANTS)
                .remove(KEY_USAGE)
                .apply()
        }
    }

    private fun persistUsageLocked() {
        prefs.edit().putString(KEY_USAGE, encodeUsage(_usage.value)).apply()
    }

    private fun readPolicy(): CachedPolicy? = runCatching {
        prefs.getString(KEY_POLICY, null)?.let(::decodePolicy)
    }.getOrNull()

    private fun readGrants(): List<CachedGrant> = runCatching {
        prefs.getString(KEY_GRANTS, null)?.let(::decodeGrants)
    }.getOrNull().orEmpty()

    private fun readUsage(): LocalUsage = runCatching {
        prefs.getString(KEY_USAGE, null)?.let(::decodeUsage)
    }.getOrNull() ?: LocalUsage()

    private fun encodePolicy(policy: CachedPolicy): String = JSONObject().apply {
        put("householdId", policy.householdId)
        put("focusName", policy.focusName)
        put("partnerName", policy.partnerName)
        put("timezone", policy.timezone)
        put("isFocusDevice", policy.isFocusDevice)
        put("demo", policy.demo)
        put("limits", JSONArray().apply {
            policy.limits.forEach { limit ->
                put(JSONObject().apply {
                    put("packageName", limit.packageName)
                    put("appLabel", limit.appLabel)
                    put("dailyLimitMinutes", limit.dailyLimitMinutes)
                    put("proposedMinutes", limit.proposedMinutes)
                    put("capEpoch", limit.capEpoch)
                })
            }
        })
    }.toString()

    private fun decodePolicy(raw: String): CachedPolicy {
        val json = JSONObject(raw)
        val limits = mutableListOf<AppLimit>()
        json.optJSONArray("limits")?.let { array ->
            for (i in 0 until array.length()) {
                val item = array.getJSONObject(i)
                limits += AppLimit(
                    packageName = item.getString("packageName"),
                    appLabel = item.optString("appLabel"),
                    dailyLimitMinutes = item.optInt("dailyLimitMinutes", 0),
                    proposedMinutes = item.optInt("proposedMinutes", 60),
                    capEpoch = item.optInt("capEpoch", 0),
                )
            }
        }
        return CachedPolicy(
            householdId = json.getString("householdId"),
            focusName = json.optString("focusName"),
            partnerName = json.optString("partnerName"),
            timezone = json.optString("timezone", "UTC"),
            limits = limits,
            isFocusDevice = json.optBoolean("isFocusDevice", false),
            demo = json.optBoolean("demo", false),
        )
    }

    private fun encodeGrants(grants: List<CachedGrant>): String = JSONArray().apply {
        grants.forEach { grant ->
            put(JSONObject().apply {
                put("id", grant.id)
                put("requestId", grant.requestId ?: JSONObject.NULL)
                put("packageName", grant.packageName)
                put("appLabel", grant.appLabel)
                put("grantMinutes", grant.grantMinutes)
                put("dayKey", grant.dayKey)
                put("source", grant.source)
                put("capEpoch", grant.capEpoch)
            })
        }
    }.toString()

    private fun decodeGrants(raw: String): List<CachedGrant> {
        val array = JSONArray(raw)
        val result = mutableListOf<CachedGrant>()
        for (i in 0 until array.length()) {
            val item = array.getJSONObject(i)
            result += CachedGrant(
                id = item.getString("id"),
                requestId = if (item.isNull("requestId")) null else item.optString("requestId"),
                packageName = item.getString("packageName"),
                appLabel = item.optString("appLabel"),
                grantMinutes = item.getInt("grantMinutes"),
                dayKey = item.getString("dayKey"),
                source = item.optString("source", "code"),
                capEpoch = item.optInt("capEpoch", 0),
            )
        }
        return result
    }

    private fun encodeUsage(usage: LocalUsage): String = JSONObject().apply {
        put("dayKey", usage.dayKey)
        put("updatedAt", usage.updatedAt)
        put("apps", JSONObject().apply {
            usage.apps.forEach { (pkg, ms) -> put(pkg, ms) }
        })
    }.toString()

    private fun decodeUsage(raw: String): LocalUsage {
        val json = JSONObject(raw)
        val apps = mutableMapOf<String, Long>()
        json.optJSONObject("apps")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                apps[key] = obj.optLong(key, 0L)
            }
        }
        return LocalUsage(
            dayKey = json.optString("dayKey"),
            apps = apps,
            updatedAt = json.optLong("updatedAt", 0L),
        )
    }

    private companion object {
        const val KEY_POLICY = "policy_json"
        const val KEY_GRANTS = "grants_json"
        const val KEY_USAGE = "usage_json"
        const val KEY_SUSPENDED = "suspended_packages"
    }
}
