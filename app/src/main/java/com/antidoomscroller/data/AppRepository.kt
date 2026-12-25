package com.antidoomscroller.data

import android.app.Application
import android.os.Build
import android.provider.Settings
import com.antidoomscroller.AppGraph
import com.antidoomscroller.enforcement.PermissionUtils
import com.antidoomscroller.enforcement.PolicyEngine
import com.antidoomscroller.messaging.PushToken
import com.antidoomscroller.model.AppLimit
import com.antidoomscroller.model.CachedGrant
import com.antidoomscroller.model.CachedPolicy
import com.antidoomscroller.model.DeviceHealth
import com.antidoomscroller.model.GRANT_CHOICES
import com.antidoomscroller.model.Grant
import com.antidoomscroller.model.Household
import com.antidoomscroller.model.IssuedCode
import com.antidoomscroller.model.RequestStatus
import com.antidoomscroller.model.Role
import com.antidoomscroller.model.SessionState
import com.antidoomscroller.model.UnlockRequest
import com.google.android.gms.tasks.Task
import com.google.firebase.FirebaseApp
import com.google.firebase.auth.FirebaseAuth
import com.google.firebase.auth.FirebaseAuthException
import com.google.firebase.auth.FirebaseUser
import com.google.firebase.auth.GoogleAuthProvider
import com.google.firebase.auth.UserProfileChangeRequest
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.antidoomscroller.backend.BackendApiException
import com.antidoomscroller.backend.BackendClient
import com.google.firebase.firestore.Query
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.ZoneId
import java.util.Base64
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class UserFacingException(message: String) : Exception(message)

/**
 * Single source of truth for both live Firebase households and the local two-role demo.
 *
 * Sensitive operations (limits, unlock codes, remote grants) go through Cloud Functions
 * in live mode. The client never writes policy or unlock state directly to Firestore.
 */
class AppRepository(
    private val app: Application,
    private val store: LocalStore,
    private val clock: com.antidoomscroller.enforcement.TrustedClock,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val firebaseReady: Boolean = FirebaseApp.getApps(app).isNotEmpty()

    private val auth: FirebaseAuth? = if (firebaseReady) FirebaseAuth.getInstance() else null
    private val db: FirebaseFirestore? = if (firebaseReady) FirebaseFirestore.getInstance() else null

    private val _session = kotlinx.coroutines.flow.MutableStateFlow<SessionState>(SessionState.Loading)
    val session = _session
    private val _household = kotlinx.coroutines.flow.MutableStateFlow<Household?>(null)
    val household = _household
    private val _role = kotlinx.coroutines.flow.MutableStateFlow<Role?>(null)
    val role = _role
    private val _limits = kotlinx.coroutines.flow.MutableStateFlow<List<AppLimit>>(emptyList())
    val limits = _limits
    private val _requests = kotlinx.coroutines.flow.MutableStateFlow<List<UnlockRequest>>(emptyList())
    val requests = _requests
    private val _grants = kotlinx.coroutines.flow.MutableStateFlow<List<Grant>>(emptyList())
    val grants = _grants
    private val _usageDocs = kotlinx.coroutines.flow.MutableStateFlow<Map<String, Map<String, Long>>>(emptyMap())
    val usageDocs = _usageDocs
    private val _deviceHealth = kotlinx.coroutines.flow.MutableStateFlow<DeviceHealth?>(null)
    val deviceHealth = _deviceHealth
    private val _serverOffsetMs = kotlinx.coroutines.flow.MutableStateFlow(0L)
    val serverOffsetMs = _serverOffsetMs
    private val _syncNotice = kotlinx.coroutines.flow.MutableStateFlow<String?>(null)
    val syncNotice = _syncNotice

    private var queryReg: ListenerRegistration? = null
    private val childRegs = mutableListOf<ListenerRegistration>()
    private var attachedUid: String? = null
    private var attachedHouseholdId: String? = null
    private var limitsLoaded = false
    private var grantsLoaded = false
    private var demoActive = false
    private var fcmToken: String? = null
    private var lastRegisteredPushKey: String? = null
    private var lastUsageSyncSignature: String? = null
    private var lastHeartbeatAt = 0L

    // Demo-only state.
    private val demoRandom = SecureRandom()
    private val demoPepper: ByteArray = ByteArray(32).also { demoRandom.nextBytes(it) }

    private data class DemoSecret(
        val hash: String,
        val expiresAt: Long,
        val grantMinutes: Int,
        val capEpoch: Int,
        var attempts: Int = 0,
        val maxAttempts: Int = 5,
    )

    private val demoSecrets = mutableMapOf<String, DemoSecret>()
    private val demoCapEpochs = mutableMapOf<String, Int>()
    private var demoTimeZone: String = ZoneId.systemDefault().id

    fun start() {
        if (!firebaseReady) {
            // Without Firebase config the APK is a local demo. Never keep enforcing stale
            // demo state from a previous process before the user re-enters demo mode.
            store.clearBackendState()
            _session.value = SessionState.SignedOut(firebaseReady = false)
            startBackgroundLoops()
            return
        }
        auth?.addAuthStateListener { onFirebaseUser(it.currentUser) }
        startBackgroundLoops()
    }

    // ---------------------------------------------------------------------------------------
    // Authentication and household lifecycle
    // ---------------------------------------------------------------------------------------

    suspend fun signUp(name: String, email: String, password: String): Result<Unit> = userResult {
        val user = requireAuth().createUserWithEmailAndPassword(email.trim(), password).awaitResult().user
            ?: throw UserFacingException("Account was created but no user was returned.")
        user.updateProfile(UserProfileChangeRequest.Builder().setDisplayName(name.trim()).build()).awaitResult()
        onFirebaseUser(auth?.currentUser)
    }

    suspend fun signIn(email: String, password: String): Result<Unit> = userResult {
        requireAuth().signInWithEmailAndPassword(email.trim(), password).awaitResult()
    }

    /** Completes Google Sign-In after Credential Manager returns a Google ID token. */
    suspend fun signInWithGoogle(idToken: String): Result<Unit> = userResult {
        if (idToken.isBlank()) throw UserFacingException("Google Sign-In didn't return an ID token. Try again.")
        requireAuth().signInWithCredential(GoogleAuthProvider.getCredential(idToken, null)).awaitResult()
    }

    suspend fun signOut(): Result<Unit> {
        if (demoActive) {
            leaveCurrentSession()
            return Result.success(Unit)
        }
        // Do not give the focus user a one-tap way to switch off enforcement: while any active
        // limit exists in a live household, only the partner can remove the cap first.
        val current = _session.value
        if (current is SessionState.SignedIn && !current.isDemo &&
            _role.value == Role.FOCUS && _limits.value.any { it.active }
        ) {
            return Result.failure(
                UserFacingException("Ask your partner to remove active limits before signing out."),
            )
        }
        if (firebaseReady) {
            auth?.signOut()
            // The auth-state listener performs the cleanup. Handle the rare case it is delayed.
            if (auth?.currentUser == null) {
                attachedUid = null
                clearAll(clearCache = true)
                _session.value = SessionState.SignedOut(firebaseReady = true)
            }
        } else {
            leaveCurrentSession()
        }
        return Result.success(Unit)
    }

    suspend fun enterDemo() {
        if (firebaseReady) auth?.signOut()
        demoActive = true
        attachedUid = null
        clearAll(clearCache = true)
        store.resetForDemo()
        demoSecrets.clear()
        demoCapEpochs.clear()
        demoTimeZone = ZoneId.systemDefault().id
        clock.anchor(System.currentTimeMillis())
        _serverOffsetMs.value = 0L
        _session.value = SessionState.SignedIn(
            uid = DEMO_UID,
            email = "maya@demo.local",
            name = "Maya",
            isDemo = true,
            demoRole = Role.FOCUS,
        )
        _household.value = Household(
            id = DEMO_HOUSEHOLD,
            name = "Maya's household",
            focusUid = DEMO_UID,
            partnerUid = DEMO_PARTNER_UID,
            focusName = "Maya",
            partnerName = "Jordan",
            inviteCode = null,
            timezone = demoTimeZone,
            policyVersion = 1L,
        )
        _role.value = Role.FOCUS
        refreshDemoCache()
    }

    suspend fun switchDemoRole(newRole: Role) {
        val current = _session.value as? SessionState.SignedIn ?: return
        if (!current.isDemo) return
        _role.value = newRole
        _session.value = current.copy(demoRole = newRole)
        refreshDemoCache()
    }

    private fun leaveCurrentSession() {
        demoActive = false
        attachedUid = null
        demoSecrets.clear()
        clearAll(clearCache = true)
        _session.value = SessionState.SignedOut(firebaseReady = firebaseReady)
    }

    private fun onFirebaseUser(user: FirebaseUser?) {
        if (demoActive) return
        if (user == null) {
            attachedUid = null
            clearAll(clearCache = true)
            _session.value = SessionState.SignedOut(
                firebaseReady = firebaseReady,
                notice = _syncNotice.value,
            )
            return
        }
        val previousUid = attachedUid
        val name = user.displayName?.takeIf { it.isNotBlank() }
            ?: user.email?.substringBefore('@')?.takeIf { it.isNotBlank() }
            ?: "User"
        _session.value = SessionState.SignedIn(
            uid = user.uid,
            email = user.email.orEmpty(),
            name = name,
            isDemo = false,
        )
        if (previousUid != user.uid) {
            // On process restart keep the cached policy until fresh data arrives so enforcement
            // has no gap. On an account switch, never reuse the previous account's cache.
            clearAll(clearCache = previousUid != null)
            attachedUid = user.uid
            attachHouseholdQuery(user.uid)
        }
        scope.launch { runCatching { syncClock() } }
        scope.launch { runCatching { ensureFcmToken() } }
    }

    private fun attachHouseholdQuery(uid: String) {
        queryReg?.remove()
        val database = db ?: return
        queryReg = database.collection("households")
            .whereArrayContains("memberUids", uid)
            .limit(1)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    _syncNotice.value = "Could not load your household: ${readError(error)}"
                    return@addSnapshotListener
                }
                _syncNotice.value = null
                val doc = snapshot?.documents?.firstOrNull()
                if (doc == null) {
                    clearHouseholdOnly(clearCache = true)
                    return@addSnapshotListener
                }
                val h = mapHousehold(doc)
                _household.value = h
                _role.value = when (uid) {
                    h.focusUid -> Role.FOCUS
                    h.partnerUid -> Role.PARTNER
                    else -> null
                }
                if (attachedHouseholdId != h.id) attachHouseholdChildren(h.id)
                if (_role.value == Role.FOCUS) pushFocusCache() else clearEnforcementCache()
            }
    }

    private fun attachHouseholdChildren(householdId: String) {
        removeChildListeners()
        attachedHouseholdId = householdId
        limitsLoaded = false
        grantsLoaded = false
        _limits.value = emptyList()
        _requests.value = emptyList()
        _grants.value = emptyList()
        _usageDocs.value = emptyMap()
        _deviceHealth.value = null
        val database = db ?: return
        val base = database.collection("households").document(householdId)

        childRegs += base.collection("limits").addSnapshotListener { snapshot, error ->
            if (error != null) {
                _syncNotice.value = "Could not load app limits: ${readError(error)}"
                return@addSnapshotListener
            }
            _limits.value = snapshot?.documents?.mapNotNull(::mapLimit).orEmpty()
                .sortedBy { it.appLabel.lowercase() }
            limitsLoaded = true
            if (_role.value == Role.FOCUS) pushFocusCache()
        }

        childRegs += base.collection("unlockRequests")
            .orderBy("createdAt", Query.Direction.DESCENDING)
            .limit(60)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    _syncNotice.value = "Could not load unlock requests: ${readError(error)}"
                    return@addSnapshotListener
                }
                _requests.value = snapshot?.documents?.mapNotNull(::mapRequest).orEmpty()
            }

        childRegs += base.collection("grants")
            .orderBy("redeemedAt", Query.Direction.DESCENDING)
            .limit(60)
            .addSnapshotListener { snapshot, error ->
                if (error != null) {
                    _syncNotice.value = "Could not load unlock grants: ${readError(error)}"
                    return@addSnapshotListener
                }
                _grants.value = snapshot?.documents?.mapNotNull(::mapGrant).orEmpty()
                grantsLoaded = true
                if (_role.value == Role.FOCUS) pushFocusCache()
            }

        childRegs += base.collection("usage")
            .orderBy("dayKey", Query.Direction.DESCENDING)
            .limit(7)
            .addSnapshotListener { snapshot, error ->
                if (error != null) return@addSnapshotListener
                val result = mutableMapOf<String, Map<String, Long>>()
                snapshot?.documents?.forEach { doc ->
                    val dayKey = doc.getString("dayKey") ?: doc.id
                    @Suppress("UNCHECKED_CAST")
                    val apps = (doc.get("apps") as? Map<String, Any?>) ?: emptyMap()
                    result[dayKey] = apps.mapValues { (it.value as? Number)?.toLong() ?: 0L }
                }
                _usageDocs.value = result
            }

        childRegs += base.collection("devices").limit(10).addSnapshotListener { snapshot, error ->
            if (error != null) return@addSnapshotListener
            val docs = snapshot?.documents.orEmpty().filter { it.getString("role") == "focus" }
            val latest = docs.maxByOrNull { it.getLong("lastSeenAt") ?: 0L }
            _deviceHealth.value = latest?.let(::mapDeviceHealth)
        }
    }

    /** Keeps the household query alive; clears nested listeners and synced state. */
    private fun clearHouseholdOnly(clearCache: Boolean) {
        removeChildListeners()
        attachedHouseholdId = null
        limitsLoaded = false
        grantsLoaded = false
        _household.value = null
        _role.value = null
        _limits.value = emptyList()
        _requests.value = emptyList()
        _grants.value = emptyList()
        _usageDocs.value = emptyMap()
        _deviceHealth.value = null
        if (clearCache) clearEnforcementCache()
    }

    private fun clearAll(clearCache: Boolean) {
        queryReg?.remove()
        queryReg = null
        clearHouseholdOnly(clearCache)
        lastRegisteredPushKey = null
        lastUsageSyncSignature = null
    }

    private fun removeChildListeners() {
        childRegs.forEach { it.remove() }
        childRegs.clear()
    }

    private fun clearEnforcementCache() {
        store.setPolicy(null)
        store.setGrants(emptyList())
        AppGraph.controller.nudge()
    }

    // ---------------------------------------------------------------------------------------
    // Household setup
    // ---------------------------------------------------------------------------------------

    suspend fun createHousehold(creatorRole: Role): Result<Unit> = userResult {
        if (demoActive) return@userResult
        val current = requireSignedIn()
        val result = callFunction(
            "createHousehold",
            mapOf(
                "role" to creatorRole.wire,
                "displayName" to current.name,
                "timezone" to ZoneId.systemDefault().id,
            ),
        )
        result.long("serverTime")?.let { applyServerTime(it) }
    }

    suspend fun joinHousehold(inviteCode: String): Result<Unit> = userResult {
        val code = inviteCode.trim().uppercase()
        if (code.length < 4) throw UserFacingException("Enter the invite code from your partner.")
        if (demoActive) return@userResult
        val current = requireSignedIn()
        val result = callFunction(
            "joinHousehold",
            mapOf(
                "inviteCode" to code,
                "displayName" to current.name,
                "timezone" to ZoneId.systemDefault().id,
            ),
        )
        result.long("serverTime")?.let { applyServerTime(it) }
    }

    suspend fun rotateInvite(): Result<String> = userResult {
        if (demoActive) return@userResult "DEMO01"
        val hid = requireHouseholdId()
        val result = callFunction("rotateInvite", mapOf("householdId" to hid))
        result.str("inviteCode") ?: throw UserFacingException("No invite code was returned.")
    }

    // ---------------------------------------------------------------------------------------
    // Limits
    // ---------------------------------------------------------------------------------------

    suspend fun proposeApp(packageName: String, appLabel: String, proposedMinutes: Int = 60): Result<Unit> =
        userResult {
            if (demoActive) {
                requireDemoRole(Role.FOCUS)
                val existing = _limits.value.firstOrNull { it.packageName == packageName }
                if (existing == null) {
                    _limits.value = (_limits.value + AppLimit(
                        packageName = packageName,
                        appLabel = appLabel,
                        dailyLimitMinutes = 0,
                        proposedMinutes = proposedMinutes,
                    )).sortedBy { it.appLabel.lowercase() }
                } else if (!existing.active) {
                    _limits.value = _limits.value.map {
                        if (it.packageName == packageName) it.copy(appLabel = appLabel, proposedMinutes = proposedMinutes) else it
                    }
                }
                refreshDemoCache()
                return@userResult
            }
            callFunction(
                "proposeApp",
                mapOf(
                    "householdId" to requireHouseholdId(),
                    "packageName" to packageName,
                    "appLabel" to appLabel,
                    "proposedMinutes" to proposedMinutes,
                ),
            )
            Unit
        }

    suspend fun removeProposedApp(packageName: String): Result<Unit> = userResult {
        if (demoActive) {
            requireDemoRole(Role.FOCUS)
            val existing = _limits.value.firstOrNull { it.packageName == packageName }
            if (existing != null && existing.active) {
                throw UserFacingException("Only your partner can remove an active limit.")
            }
            _limits.value = _limits.value.filterNot { it.packageName == packageName }
            refreshDemoCache()
            return@userResult
        }
        callFunction(
            "removeProposedApp",
            mapOf("householdId" to requireHouseholdId(), "packageName" to packageName),
        )
        Unit
    }

    suspend fun setLimit(packageName: String, appLabel: String, dailyLimitMinutes: Int): Result<Unit> =
        userResult {
            if (dailyLimitMinutes !in 1..MAX_DAILY_MINUTES) {
                throw UserFacingException("Choose a limit between 1 minute and 24 hours.")
            }
            if (demoActive) {
                requireDemoRole(Role.PARTNER)
                val existing = _limits.value.firstOrNull { it.packageName == packageName }
                // Every save of a cap starts a new epoch. Older top-ups no longer count for this
                // app, and any outstanding codes tied to the previous epoch become invalid.
                val nextEpoch = maxOf(demoCapEpochs[packageName] ?: 0, existing?.capEpoch ?: 0) + 1
                demoCapEpochs[packageName] = nextEpoch
                val updated = if (existing == null) {
                    AppLimit(packageName, appLabel, dailyLimitMinutes, dailyLimitMinutes, capEpoch = nextEpoch)
                } else {
                    existing.copy(
                        appLabel = appLabel.ifBlank { existing.appLabel },
                        dailyLimitMinutes = dailyLimitMinutes,
                        proposedMinutes = dailyLimitMinutes,
                        capEpoch = nextEpoch,
                    )
                }
                _limits.value = (_limits.value.filterNot { it.packageName == packageName } + updated)
                    .sortedBy { it.appLabel.lowercase() }
                refreshDemoCache()
                return@userResult
            }
            callFunction(
                "setLimit",
                mapOf(
                    "householdId" to requireHouseholdId(),
                    "packageName" to packageName,
                    "appLabel" to appLabel,
                    "dailyLimitMinutes" to dailyLimitMinutes,
                ),
            )
            Unit
        }

    suspend fun removeLimit(packageName: String): Result<Unit> = userResult {
        if (demoActive) {
            requireDemoRole(Role.PARTNER)
            val existing = _limits.value.firstOrNull { it.packageName == packageName }
            demoCapEpochs[packageName] = maxOf(demoCapEpochs[packageName] ?: 0, existing?.capEpoch ?: 0) + 1
            _limits.value = _limits.value.filterNot { it.packageName == packageName }
            refreshDemoCache()
            return@userResult
        }
        callFunction(
            "removeLimit",
            mapOf("householdId" to requireHouseholdId(), "packageName" to packageName),
        )
        Unit
    }

    // ---------------------------------------------------------------------------------------
    // Unlock requests, codes and remote grants
    // ---------------------------------------------------------------------------------------

    suspend fun requestUnlock(
        packageName: String,
        appLabel: String,
        preferredMinutes: Int,
        note: String,
    ): Result<String> = userResult {
        if (preferredMinutes !in GRANT_CHOICES) throw UserFacingException("Choose a valid time option.")
        if (demoActive) {
            requireDemoRole(Role.FOCUS)
            val limit = _limits.value.firstOrNull { it.packageName == packageName && it.active }
                ?: throw UserFacingException("That app has no active daily limit.")
            val now = clock.nowMs()
            val existing = _requests.value.firstOrNull {
                it.packageName == packageName && it.effectiveStatus(now).isOpen
            }
            if (existing != null) return@userResult existing.id
            val id = "demo-req-${now}-${demoRandom.nextInt(1000, 9999)}"
            val h = _household.value ?: throw UserFacingException("Household is not ready.")
            val request = UnlockRequest(
                id = id,
                householdId = h.id,
                packageName = packageName,
                appLabel = appLabel.ifBlank { limit.appLabel },
                requestedMinutes = preferredMinutes,
                note = note.trim().take(280),
                status = RequestStatus.PENDING,
                grantMinutes = null,
                createdAt = now,
                expiresAt = now + REQUEST_TTL_MS,
                codeIssuedAt = null,
                codeExpiresAt = null,
                resolvedAt = null,
                focusName = h.focusName,
                redemptionMethod = null,
            )
            _requests.value = listOf(request) + _requests.value
            return@userResult id
        }
        val result = callFunction(
            "requestUnlock",
            mapOf(
                "householdId" to requireHouseholdId(),
                "packageName" to packageName,
                "appLabel" to appLabel,
                "requestedMinutes" to preferredMinutes,
                "note" to note.trim(),
            ),
        )
        result.str("requestId") ?: throw UserFacingException("The request was sent but no id was returned.")
    }

    suspend fun issueCode(requestId: String, grantMinutes: Int): Result<IssuedCode> = userResult {
        if (grantMinutes !in GRANT_CHOICES) throw UserFacingException("Choose a valid time option.")
        if (demoActive) {
            requireDemoRole(Role.PARTNER)
            val now = clock.nowMs()
            val request = _requests.value.firstOrNull { it.id == requestId }
                ?: throw UserFacingException("That request no longer exists.")
            if (!request.effectiveStatus(now).isOpen) {
                throw UserFacingException("That request is no longer open.")
            }
            val limit = _limits.value.firstOrNull { it.packageName == request.packageName && it.active }
                ?: throw UserFacingException("That app has no active daily limit.")
            val code = "%06d".format(demoRandom.nextInt(1_000_000))
            val expiresAt = now + CODE_TTL_MS
            demoSecrets[requestId] = DemoSecret(
                hash = demoHash(requestId, code),
                expiresAt = expiresAt,
                grantMinutes = grantMinutes,
                capEpoch = limit.capEpoch,
            )
            _requests.value = _requests.value.map {
                if (it.id == requestId) it.copy(
                    status = RequestStatus.CODE_ISSUED,
                    grantMinutes = grantMinutes,
                    codeIssuedAt = now,
                    codeExpiresAt = expiresAt,
                ) else it
            }
            return@userResult IssuedCode(code, expiresAt, grantMinutes, now)
        }
        val result = callFunction(
            "issueCode",
            mapOf(
                "householdId" to requireHouseholdId(),
                "requestId" to requestId,
                "grantMinutes" to grantMinutes,
            ),
        )
        val code = result.str("code") ?: throw UserFacingException("No code was returned.")
        val expiresAt = result.long("expiresAt") ?: throw UserFacingException("No expiry was returned.")
        val serverTime = result.long("serverTime") ?: System.currentTimeMillis()
        applyServerTime(serverTime)
        IssuedCode(code, expiresAt, grantMinutes, serverTime)
    }

    /** Partner-only direct grant. Works with an open request or proactively for an active limit. */
    suspend fun remoteGrant(
        requestId: String?,
        packageName: String?,
        appLabel: String?,
        grantMinutes: Int,
    ): Result<Grant> = userResult {
        if (grantMinutes !in GRANT_CHOICES) throw UserFacingException("Choose a valid time option.")
        if (demoActive) {
            requireDemoRole(Role.PARTNER)
            val now = clock.nowMs()
            val h = _household.value ?: throw UserFacingException("Household is not ready.")
            val request = requestId?.let { id -> _requests.value.firstOrNull { it.id == id } }
            if (requestId != null) {
                if (request == null) throw UserFacingException("That request no longer exists.")
                if (!request.effectiveStatus(now).isOpen) throw UserFacingException("That request is no longer open.")
            }
            val pkg = request?.packageName ?: packageName ?: throw UserFacingException("Choose an app.")
            val label = request?.appLabel ?: appLabel ?: _limits.value.firstOrNull { it.packageName == pkg }?.appLabel ?: pkg
            val limit = _limits.value.firstOrNull { it.packageName == pkg && it.active }
                ?: throw UserFacingException("That app has no active daily limit.")
            val dayKey = PolicyEngine.dayKey(now, h.timezone)
            val grant = Grant(
                id = "demo-grant-${now}-${demoRandom.nextInt(1000, 9999)}",
                requestId = requestId,
                packageName = pkg,
                appLabel = label.ifBlank { limit.appLabel },
                grantMinutes = grantMinutes,
                dayKey = dayKey,
                issuedAt = now,
                redeemedAt = now,
                source = "remote",
                capEpoch = limit.capEpoch,
            )
            _grants.value = listOf(grant) + _grants.value
            if (request != null) {
                demoSecrets.remove(request.id)
                _requests.value = _requests.value.map {
                    if (it.id == request.id) it.copy(
                        status = RequestStatus.REDEEMED,
                        grantMinutes = grantMinutes,
                        resolvedAt = now,
                        redemptionMethod = "remote",
                        codeExpiresAt = null,
                    ) else it
                }
            }
            refreshDemoCache()
            return@userResult grant
        }
        val payload = buildMap<String, Any> {
            put("householdId", requireHouseholdId())
            put("grantMinutes", grantMinutes)
            if (requestId != null) {
                put("requestId", requestId)
            } else {
                put("packageName", packageName ?: throw UserFacingException("Choose an app."))
                put("appLabel", appLabel.orEmpty())
            }
        }
        val result = callFunction("remoteGrant", payload)
        result.long("serverTime")?.let(::applyServerTime)
        Grant(
            id = result.str("grantId") ?: "grant",
            requestId = requestId,
            packageName = result.str("packageName") ?: packageName.orEmpty(),
            appLabel = result.str("appLabel") ?: appLabel.orEmpty(),
            grantMinutes = result.int("grantMinutes") ?: grantMinutes,
            dayKey = result.str("dayKey") ?: PolicyEngine.dayKey(clock.nowMs(), _household.value?.timezone ?: "UTC"),
            issuedAt = result.long("issuedAt") ?: clock.nowMs(),
            redeemedAt = result.long("redeemedAt") ?: clock.nowMs(),
            source = "remote",
            capEpoch = result.int("capEpoch") ?: 0,
        )
    }

    suspend fun redeemCode(requestId: String, code: String): Result<Grant> = userResult {
        val cleanCode = code.trim()
        if (!cleanCode.matches(Regex("\\d{6}"))) throw UserFacingException("Enter the 6-digit code from your partner.")
        if (demoActive) {
            requireDemoRole(Role.FOCUS)
            val now = clock.nowMs()
            val h = _household.value ?: throw UserFacingException("Household is not ready.")
            val request = _requests.value.firstOrNull { it.id == requestId }
                ?: throw UserFacingException("That request no longer exists.")
            if (request.status != RequestStatus.CODE_ISSUED) {
                throw UserFacingException(
                    when (request.effectiveStatus(now)) {
                        RequestStatus.REDEEMED -> "This request has already been unlocked."
                        RequestStatus.EXPIRED -> "This request has expired. Ask again."
                        RequestStatus.DENIED -> "Your partner declined this request."
                        RequestStatus.CANCELLED -> "This request was cancelled."
                        else -> "Your partner has not issued a code yet."
                    },
                )
            }
            val secret = demoSecrets[requestId]
            if (secret == null || now > secret.expiresAt) {
                demoSecrets.remove(requestId)
                _requests.value = _requests.value.map {
                    if (it.id == requestId) it.copy(status = RequestStatus.PENDING, codeExpiresAt = null, grantMinutes = null) else it
                }
                throw UserFacingException("That code has expired. Ask your partner to generate a new one.")
            }
            val currentLimit = _limits.value.firstOrNull { it.packageName == request.packageName && it.active }
            if (secret != null && (currentLimit == null || currentLimit.capEpoch != secret.capEpoch)) {
                // The partner changed or removed the cap after this code was issued.
                demoSecrets.remove(requestId)
                _requests.value = _requests.value.map {
                    if (it.id == requestId) it.copy(
                        status = RequestStatus.PENDING,
                        codeExpiresAt = null,
                        grantMinutes = null,
                    ) else it
                }
                throw UserFacingException("That code is no longer valid because the app's limit changed. Ask your partner for a new code.")
            }
            if (!constantTimeEquals(demoHash(requestId, cleanCode), secret.hash)) {
                secret.attempts += 1
                val remaining = (secret.maxAttempts - secret.attempts).coerceAtLeast(0)
                if (remaining == 0) {
                    demoSecrets.remove(requestId)
                    _requests.value = _requests.value.map {
                        if (it.id == requestId) it.copy(
                            status = RequestStatus.PENDING,
                            codeExpiresAt = null,
                            grantMinutes = null,
                        ) else it
                    }
                    throw UserFacingException("Incorrect code. No attempts left — ask your partner for a new code.")
                }
                throw UserFacingException("Incorrect code. $remaining attempt${if (remaining == 1) "" else "s"} left.")
            }
            demoSecrets.remove(requestId)
            val dayKey = PolicyEngine.dayKey(now, h.timezone)
            val grant = Grant(
                id = "demo-grant-${now}-${demoRandom.nextInt(1000, 9999)}",
                requestId = requestId,
                packageName = request.packageName,
                appLabel = request.appLabel,
                grantMinutes = secret.grantMinutes,
                dayKey = dayKey,
                issuedAt = request.codeIssuedAt ?: now,
                redeemedAt = now,
                source = "code",
                capEpoch = secret.capEpoch,
            )
            _grants.value = listOf(grant) + _grants.value
            _requests.value = _requests.value.map {
                if (it.id == requestId) it.copy(
                    status = RequestStatus.REDEEMED,
                    grantMinutes = secret.grantMinutes,
                    resolvedAt = now,
                    redemptionMethod = "code",
                    codeExpiresAt = null,
                ) else it
            }
            refreshDemoCache()
            return@userResult grant
        }
        val result = callFunction(
            "redeemCode",
            mapOf(
                "householdId" to requireHouseholdId(),
                "requestId" to requestId,
                "code" to cleanCode,
            ),
        )
        result.long("serverTime")?.let(::applyServerTime)
        Grant(
            id = result.str("grantId") ?: "grant",
            requestId = requestId,
            packageName = result.str("packageName").orEmpty(),
            appLabel = result.str("appLabel").orEmpty(),
            grantMinutes = result.int("grantMinutes") ?: 0,
            dayKey = result.str("dayKey") ?: "",
            issuedAt = result.long("issuedAt") ?: clock.nowMs(),
            redeemedAt = result.long("redeemedAt") ?: clock.nowMs(),
            source = "code",
            capEpoch = result.int("capEpoch") ?: 0,
        )
    }

    suspend fun denyRequest(requestId: String): Result<Unit> = userResult {
        if (demoActive) {
            requireDemoRole(Role.PARTNER)
            val now = clock.nowMs()
            val request = _requests.value.firstOrNull { it.id == requestId }
            if (request == null || !request.effectiveStatus(now).isOpen) {
                throw UserFacingException("That request is no longer open.")
            }
            demoSecrets.remove(requestId)
            _requests.value = _requests.value.map {
                if (it.id == requestId) it.copy(
                    status = RequestStatus.DENIED,
                    resolvedAt = now,
                    codeExpiresAt = null,
                ) else it
            }
            return@userResult
        }
        callFunction(
            "denyRequest",
            mapOf("householdId" to requireHouseholdId(), "requestId" to requestId),
        )
        Unit
    }

    suspend fun cancelRequest(requestId: String): Result<Unit> = userResult {
        if (demoActive) {
            requireDemoRole(Role.FOCUS)
            val now = clock.nowMs()
            val request = _requests.value.firstOrNull { it.id == requestId }
            if (request == null || !request.effectiveStatus(now).isOpen) {
                throw UserFacingException("That request is no longer open.")
            }
            demoSecrets.remove(requestId)
            _requests.value = _requests.value.map {
                if (it.id == requestId) it.copy(
                    status = RequestStatus.CANCELLED,
                    resolvedAt = now,
                    codeExpiresAt = null,
                ) else it
            }
            return@userResult
        }
        callFunction(
            "cancelRequest",
            mapOf("householdId" to requireHouseholdId(), "requestId" to requestId),
        )
        Unit
    }

    // ---------------------------------------------------------------------------------------
    // Sync helpers
    // ---------------------------------------------------------------------------------------

    suspend fun syncClock(): Result<Long> = userResult {
        if (demoActive) return@userResult clock.nowMs()
        val result = callFunction("syncClock", emptyMap())
        val serverTime = result.long("serverTime") ?: throw UserFacingException("No server time returned.")
        applyServerTime(serverTime)
        serverTime
    }

    private fun applyServerTime(serverTime: Long) {
        clock.anchor(serverTime)
        _serverOffsetMs.value = clock.serverOffsetMs
    }

    private fun startBackgroundLoops() {
        scope.launch {
            while (isActive) {
                delay(5_000)
                if (!demoActive && firebaseReady) runCatching { ensurePushRegistered() }
            }
        }
        scope.launch {
            while (isActive) {
                delay(10_000)
                if (!demoActive && firebaseReady) runCatching { syncUsageIfNeeded() }
            }
        }
        scope.launch {
            while (isActive) {
                delay(20_000)
                if (!demoActive && firebaseReady) runCatching { sendHeartbeatIfNeeded() }
            }
        }
    }

    private suspend fun ensureFcmToken(): String? {
        fcmToken?.let { return it }
        PushToken.value?.let {
            fcmToken = it
            return it
        }
        if (!firebaseReady) return null
        val token = runCatching { FirebaseMessaging.getInstance().token.awaitResult() }.getOrNull()
        if (!token.isNullOrBlank()) {
            fcmToken = token
            PushToken.value = token
        }
        return fcmToken
    }

    private suspend fun ensurePushRegistered() {
        val h = _household.value ?: return
        val current = _session.value as? SessionState.SignedIn ?: return
        if (current.isDemo) return
        val incoming = PushToken.value
        if (!incoming.isNullOrBlank() && incoming != fcmToken) {
            fcmToken = incoming
            lastRegisteredPushKey = null
        }
        val token = ensureFcmToken() ?: return
        val key = "${h.id}|$token"
        if (lastRegisteredPushKey == key) return
        callFunction(
            "registerDevice",
            mapOf(
                "householdId" to h.id,
                "fcmToken" to token,
                "deviceId" to deviceId(),
                "deviceLabel" to deviceLabel(),
                "appVersion" to appVersion(),
            ),
        )
        lastRegisteredPushKey = key
    }

    private suspend fun sendHeartbeatIfNeeded() {
        val h = _household.value ?: return
        if (_role.value != Role.FOCUS) return
        val snapshot = PermissionUtils.snapshot(app)
        val now = clock.nowMs()
        if (now - lastHeartbeatAt < 15_000L) return
        val token = fcmToken ?: PushToken.value
        callFunction(
            "heartbeat",
            mapOf(
                "householdId" to h.id,
                "deviceId" to deviceId(),
                "deviceLabel" to deviceLabel(),
                "appVersion" to appVersion(),
                "fcmToken" to (token ?: ""),
                "health" to mapOf(
                    "accessibilityEnabled" to snapshot.accessibility,
                    "usageAccess" to snapshot.usageAccess,
                    "notificationsEnabled" to snapshot.notifications,
                    "batteryExempt" to snapshot.batteryExempt,
                    "isDeviceOwner" to snapshot.isDeviceOwner,
                    "engine" to snapshot.engine,
                ),
            ),
        )
        lastHeartbeatAt = now
    }

    private suspend fun syncUsageIfNeeded() {
        val h = _household.value ?: return
        if (_role.value != Role.FOCUS) return
        val usage = store.usage.value
        if (usage.dayKey.isBlank() || usage.apps.isEmpty()) return
        val signature = "${h.id}|${usage.dayKey}|${usage.apps}|${usage.updatedAt / 4_000L}"
        if (signature == lastUsageSyncSignature) return
        callFunction(
            "syncUsage",
            mapOf(
                "householdId" to h.id,
                "dayKey" to usage.dayKey,
                "apps" to usage.apps,
            ),
        )
        lastUsageSyncSignature = signature
    }

    private fun pushFocusCache() {
        val h = _household.value ?: return
        if (_role.value != Role.FOCUS) {
            clearEnforcementCache()
            return
        }
        if (!limitsLoaded || !grantsLoaded) return
        store.setPolicy(
            CachedPolicy(
                householdId = h.id,
                focusName = h.focusName,
                partnerName = h.partnerName,
                timezone = h.timezone,
                limits = _limits.value,
                isFocusDevice = true,
                demo = false,
            ),
        )
        store.setGrants(_grants.value.map { it.toCached() })
        AppGraph.controller.nudge()
    }

    private fun refreshDemoCache() {
        val h = _household.value ?: return
        store.setPolicy(
            CachedPolicy(
                householdId = h.id,
                focusName = h.focusName,
                partnerName = h.partnerName,
                timezone = h.timezone,
                limits = _limits.value,
                isFocusDevice = true,
                demo = true,
            ),
        )
        store.setGrants(_grants.value.map { it.toCached() })
        AppGraph.controller.nudge()
    }

    private fun Grant.toCached() = CachedGrant(
        id = id,
        requestId = requestId,
        packageName = packageName,
        appLabel = appLabel,
        grantMinutes = grantMinutes,
        dayKey = dayKey,
        source = source,
        capEpoch = capEpoch,
    )

    private fun demoHash(requestId: String, code: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(demoPepper)
        digest.update(":$requestId:$code".toByteArray(Charsets.UTF_8))
        return Base64.getEncoder().encodeToString(digest.digest())
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        val left = a.toByteArray(Charsets.UTF_8)
        val right = b.toByteArray(Charsets.UTF_8)
        if (left.size != right.size) return false
        var diff = 0
        for (i in left.indices) diff = diff or (left[i].toInt() xor right[i].toInt())
        return diff == 0
    }

    // ---------------------------------------------------------------------------------------
    // Invariants, callable plumbing and mappers
    // ---------------------------------------------------------------------------------------

    private fun requireAuth(): FirebaseAuth =
        auth ?: throw UserFacingException("Firebase is not configured in this build.")

    private fun requireSignedIn(): SessionState.SignedIn =
        _session.value as? SessionState.SignedIn ?: throw UserFacingException("Sign in first.")

    private fun requireHouseholdId(): String =
        _household.value?.id ?: throw UserFacingException("Join or create a household first.")

    private fun requireDemoRole(expected: Role) {
        if (_role.value != expected) {
            throw UserFacingException(
                when (expected) {
                    Role.FOCUS -> "Switch to the Focus user view to do that in the demo."
                    Role.PARTNER -> "Switch to the Partner view to do that in the demo."
                },
            )
        }
    }

    private suspend fun <T> userResult(block: suspend () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: Exception) {
        Result.failure(UserFacingException(readError(e)))
    }

    private suspend fun callFunction(name: String, data: Map<String, Any>): Map<*, *> {
        val firebaseAuth = auth ?: throw UserFacingException("Firebase is not configured in this build.")
        val user = firebaseAuth.currentUser ?: throw UserFacingException("Sign in first.")
        val token = user.getIdToken(false).awaitResult().token
            ?: throw UserFacingException("Sign in first.")
        return try {
            withContext(Dispatchers.IO) { BackendClient.call(name, data, token) }
        } catch (e: BackendApiException) {
            if (e.statusCode == 401) {
                // Token may have expired or been revoked; refresh once and retry.
                val fresh = firebaseAuth.currentUser?.getIdToken(true)?.awaitResult()?.token
                    ?: throw UserFacingException("Sign in first.")
                withContext(Dispatchers.IO) { BackendClient.call(name, data, fresh) }
            } else {
                throw e
            }
        }
    }

    private fun readError(error: Throwable): String = when (error) {
        is UserFacingException -> error.message ?: "Something went wrong."
        is BackendApiException -> when (error.statusCode) {
            401 -> "Sign in again to continue."
            else -> error.message?.takeIf { it.isNotBlank() } ?: "The request could not be completed."
        }
        is IOException -> "Can't reach the unlock service. Check your connection and try again."
        is FirebaseAuthException -> when (error.errorCode) {
            "ERROR_INVALID_CREDENTIAL", "ERROR_WRONG_PASSWORD", "ERROR_USER_NOT_FOUND" ->
                "Email or password is incorrect."
            "ERROR_EMAIL_ALREADY_IN_USE" -> "An account already exists for that email."
            "ERROR_WEAK_PASSWORD" -> "Use a password with at least 8 characters."
            "ERROR_INVALID_EMAIL" -> "Enter a valid email address."
            "ERROR_NETWORK_REQUEST_FAILED" -> "No connection. Check your internet and try again."
            "ERROR_ACCOUNT_EXISTS_WITH_DIFFERENT_CREDENTIAL" ->
                "An account already exists for this email with a different sign-in method. Use the method you signed up with."
            "ERROR_CREDENTIAL_ALREADY_IN_USE" ->
                "That Google account is already linked to another sign-in. Try the other method."
            "ERROR_OPERATION_NOT_ALLOWED" -> "Google Sign-In isn't enabled for this Firebase project yet."
            "ERROR_API_NOT_AVAILABLE" -> "Google Sign-In isn't available on this device. Check Google Play services, or use email."
            else -> error.message ?: "Authentication failed."
        }
        else -> error.message?.takeIf { it.isNotBlank() } ?: "Something went wrong."
    }

    private fun deviceId(): String = try {
        Settings.Secure.getString(app.contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf { it.isNotBlank() } ?: "unknown-device"
    } catch (_: Exception) {
        "unknown-device"
    }

    private fun deviceLabel(): String = "${Build.MANUFACTURER.replaceFirstChar { it.uppercase() }} ${Build.MODEL}".trim()

    private fun appVersion(): String = runCatching {
        app.packageManager.getPackageInfo(app.packageName, 0).versionName ?: "unknown"
    }.getOrDefault("unknown")

    private fun mapHousehold(doc: DocumentSnapshot): Household = Household(
        id = doc.id,
        name = doc.getString("name")?.takeIf { it.isNotBlank() } ?: "Household",
        focusUid = doc.getString("focusUid"),
        partnerUid = doc.getString("partnerUid"),
        focusName = doc.getString("focusName").orEmpty(),
        partnerName = doc.getString("partnerName").orEmpty(),
        inviteCode = doc.getString("inviteCode"),
        timezone = doc.getString("timezone")?.takeIf { it.isNotBlank() } ?: "UTC",
        policyVersion = doc.getLong("policyVersion") ?: 0L,
        inviteExpiresAt = doc.getLong("inviteExpiresAt") ?: 0L,
    )

    private fun mapLimit(doc: DocumentSnapshot): AppLimit? {
        val pkg = doc.getString("packageName") ?: doc.id.takeIf { it.isNotBlank() } ?: return null
        return AppLimit(
            packageName = pkg,
            appLabel = doc.getString("appLabel").orEmpty(),
            dailyLimitMinutes = (doc.getLong("dailyLimitMinutes") ?: 0L).toInt(),
            proposedMinutes = (doc.getLong("proposedMinutes") ?: 60L).toInt(),
            capEpoch = (doc.getLong("capEpoch") ?: 0L).toInt(),
        )
    }

    private fun mapRequest(doc: DocumentSnapshot): UnlockRequest = UnlockRequest(
        id = doc.id,
        householdId = doc.getString("householdId").orEmpty(),
        packageName = doc.getString("packageName").orEmpty(),
        appLabel = doc.getString("appLabel").orEmpty(),
        requestedMinutes = (doc.getLong("requestedMinutes") ?: 15L).toInt(),
        note = doc.getString("note").orEmpty(),
        status = RequestStatus.from(doc.getString("status")),
        grantMinutes = if (doc.contains("grantMinutes")) doc.getLong("grantMinutes")?.toInt() else null,
        createdAt = doc.getLong("createdAt") ?: 0L,
        expiresAt = doc.getLong("expiresAt") ?: 0L,
        codeIssuedAt = doc.getLong("codeIssuedAt"),
        codeExpiresAt = doc.getLong("codeExpiresAt"),
        resolvedAt = doc.getLong("resolvedAt"),
        focusName = doc.getString("focusName").orEmpty(),
        redemptionMethod = doc.getString("redemptionMethod"),
    )

    private fun mapGrant(doc: DocumentSnapshot): Grant? {
        val pkg = doc.getString("packageName") ?: return null
        return Grant(
            id = doc.id,
            requestId = doc.getString("requestId"),
            packageName = pkg,
            appLabel = doc.getString("appLabel").orEmpty(),
            grantMinutes = (doc.getLong("grantMinutes") ?: 0L).toInt(),
            dayKey = doc.getString("dayKey").orEmpty(),
            issuedAt = doc.getLong("issuedAt") ?: 0L,
            redeemedAt = doc.getLong("redeemedAt") ?: 0L,
            source = doc.getString("source") ?: "code",
            capEpoch = (doc.getLong("capEpoch") ?: 0L).toInt(),
        )
    }

    private fun mapDeviceHealth(doc: DocumentSnapshot): DeviceHealth {
        val health = doc.get("health") as? Map<*, *> ?: emptyMap<String, Any>()
        fun flag(key: String): Boolean = health[key] as? Boolean ?: false
        return DeviceHealth(
            accessibilityEnabled = flag("accessibilityEnabled"),
            usageAccess = flag("usageAccess"),
            notificationsEnabled = flag("notificationsEnabled"),
            batteryExempt = flag("batteryExempt"),
            isDeviceOwner = flag("isDeviceOwner"),
            engine = health["engine"] as? String ?: "overlay",
            lastSeenAt = doc.getLong("lastSeenAt") ?: 0L,
            appVersion = doc.getString("appVersion").orEmpty(),
            deviceLabel = doc.getString("deviceLabel").orEmpty(),
        )
    }

    private fun Map<*, *>.str(key: String): String? = this[key] as? String
    private fun Map<*, *>.int(key: String): Int? = (this[key] as? Number)?.toInt()
    private fun Map<*, *>.long(key: String): Long? = (this[key] as? Number)?.toLong()

    private suspend fun <T> Task<T>.awaitResult(): T = suspendCancellableCoroutine { cont ->
        addOnCompleteListener { task ->
            if (task.isSuccessful) {
                @Suppress("UNCHECKED_CAST")
                cont.resume(task.result as T)
            } else {
                cont.resumeWithException(
                    task.exception ?: IllegalStateException("The request did not complete."),
                )
            }
        }
    }

    companion object {
        const val CODE_TTL_MS = 5 * 60 * 1000L
        const val REQUEST_TTL_MS = 2 * 60 * 60 * 1000L
        const val MAX_DAILY_MINUTES = 1440
        const val DEMO_UID = "demo-focus-user"
        const val DEMO_PARTNER_UID = "demo-partner"
        const val DEMO_HOUSEHOLD = "demo-household"
    }
}
