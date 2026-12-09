package com.nuvio.app.core.auth

import co.touchlab.kermit.Logger
import com.nuvio.app.core.network.SupabaseProvider
import com.nuvio.app.core.storage.LocalAccountDataCleaner
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.exception.AuthRestException
import io.github.jan.supabase.auth.providers.builtin.Email
import io.github.jan.supabase.auth.status.SessionStatus
import io.github.jan.supabase.exceptions.RestException
import io.github.jan.supabase.functions.functions
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import nuvio.composeapp.generated.resources.*
import org.jetbrains.compose.resources.getString

private const val KEY_HAD_ACCOUNT_SESSION = "had_account_session"
private const val KEY_SIGNED_OUT_NOTICE = "signed_out_notice"

object AuthRepository {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val log = Logger.withTag("AuthRepository")

    private val _state = MutableStateFlow<AuthState>(AuthState.Loading)
    val state: StateFlow<AuthState> = _state.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    private var initialized = false
    private var sessionStatusJob: Job? = null
    private var validatedRemoteUserId: String? = null
    private val refreshMutex = Mutex()

    fun initialize() {
        if (initialized) return
        initialized = true

        // Forbidden Video: the account is the forbiddentv.com one (shared with the TV app).
        // Everything else in the app runs in its local mode for that account.
        val user = com.nuvio.app.core.fvaccount.ForbiddenAccount.username
        if (com.nuvio.app.core.fvaccount.ForbiddenAccount.isSignedIn && user != null) {
            AuthStorage.saveAnonymousUserId(fvUserId(user))
            _state.value = AuthState.Authenticated(userId = fvUserId(user), email = user, isAnonymous = true)
        } else {
            AuthStorage.clearAnonymousUserId()
            _state.value = AuthState.Unauthenticated
        }
    }

    private fun fvUserId(username: String) = "fv-" + username.trim().lowercase()

    /** Called when the website rejects the saved sign-in (e.g. password changed). */
    fun onAccountSignedOutRemotely() {
        if (_state.value !is AuthState.Authenticated) return
        AuthStorage.clearAnonymousUserId()
        _error.value = "You were signed out. Please sign in again."
        _state.value = AuthState.Unauthenticated
    }

    private suspend fun validateRemoteSession(userId: String): Boolean {
        if (userId.isBlank() || validatedRemoteUserId == userId) return true

        return runCatching {
            SupabaseProvider.client.auth.retrieveUserForCurrentSession(false)
            validatedRemoteUserId = userId
            true
        }.getOrElse { e ->
            val invalid = if (e.isJwtExpiredError()) refreshRejected() else e.isInvalidSessionError()
            if (invalid) {
                log.w(e) { "Stored Supabase session no longer belongs to an active account; clearing local auth" }
                clearLocalSessionAfterRemoteInvalidation()
                false
            } else {
                log.w(e) { "Unable to validate stored Supabase session; keeping cached auth state" }
                true
            }
        }
    }

    @OptIn(ExperimentalUuidApi::class)
    fun signInAnonymously() {
        _error.value = null
        val userId = Uuid.random().toString()
        AuthStorage.saveAnonymousUserId(userId)
        _state.value = AuthState.Authenticated(
            userId = userId,
            email = null,
            isAnonymous = true,
        )
    }

    suspend fun signUpWithEmail(email: String, password: String): Result<Unit> =
        signInForbidden(email, password, register = true)

    suspend fun signInWithEmail(email: String, password: String): Result<Unit> =
        signInForbidden(email, password, register = false)

    private suspend fun signInForbidden(username: String, password: String, register: Boolean): Result<Unit> {
        _error.value = null
        return com.nuvio.app.core.fvaccount.ForbiddenAccount.signIn(username, password, register)
            .map { name ->
                // A different account than this phone last used starts fresh: its own profiles,
                // Continue Watching and Library come from the account, nothing carries over.
                val fv = com.nuvio.app.core.fvaccount.FvStorage
                val last = fv.getString("last_account")
                if (last != null && !last.equals(name, ignoreCase = true)) {
                    runCatching { LocalAccountDataCleaner.wipe() }
                    com.nuvio.app.core.fvaccount.ForbiddenSync.forgetSyncState()
                    fv.putString("kids_ages", null)
                    com.nuvio.app.features.profiles.ProfileRepository.clearInMemory()
                }
                fv.putString("last_account", name)
                // The account's saved copy (profile names, avatars, kids ages …) always wins at sign-in.
                com.nuvio.app.core.fvaccount.ForbiddenSync.forgetSyncState()
                com.nuvio.app.core.fvaccount.ForbiddenSync.restoring.value = true
                AuthStorage.saveAnonymousUserId(fvUserId(name))
                AuthStorage.saveFlag(KEY_SIGNED_OUT_NOTICE, false)
                _state.value = AuthState.Authenticated(userId = fvUserId(name), email = name, isAnonymous = true)
                // Bring this account's addons and profiles over (shared with the TV app).
                // Runs on the sync's own scope, so it finishes even after the sign-in screen closes.
                com.nuvio.app.core.fvaccount.ForbiddenSync.restoreAfterSignIn()
                Unit
            }
            .onFailure { e ->
                log.e(e) { "Sign-in failed" }
                _error.value = e.message ?: if (register) "Couldn't create the account." else "Couldn't sign in."
            }
    }

    suspend fun signOut(): Result<Unit> {
        _error.value = null
        // Save this phone's latest changes to the account first; profiles stay on the account.
        runCatching { com.nuvio.app.core.fvaccount.ForbiddenSync.syncNow() }
        runCatching { com.nuvio.app.core.fvaccount.ForbiddenAccount.signOut() }
        AuthStorage.clearAnonymousUserId()
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        AuthStorage.saveFlag(KEY_SIGNED_OUT_NOTICE, false)
        validatedRemoteUserId = null
        val localCleanup = runCatching { LocalAccountDataCleaner.wipe() }
        com.nuvio.app.core.fvaccount.ForbiddenSync.forgetSyncState()
        com.nuvio.app.core.fvaccount.FvStorage.putString("kids_ages", null)
        _state.value = AuthState.Unauthenticated
        return localCleanup
    }

    suspend fun prepareForServerSwitch(): Result<Unit> {
        _error.value = null
        val anonymousClear = runCatching { AuthStorage.clearAnonymousUserId() }
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        validatedRemoteUserId = null
        val sessionClear = runCatching { SupabaseProvider.client.auth.clearSession() }
        _state.value = AuthState.Unauthenticated
        val failure = anonymousClear.exceptionOrNull() ?: sessionClear.exceptionOrNull()
        val cancellation = sessionClear.exceptionOrNull() as? CancellationException
        if (cancellation != null) throw cancellation
        return if (failure == null) Result.success(Unit) else Result.failure(failure)
    }

    fun reinitialize() {
        sessionStatusJob?.cancel()
        sessionStatusJob = null
        initialized = false
        validatedRemoteUserId = null
        _state.value = AuthState.Loading
        initialize()
    }

    /** Forbidden Video: there's no Nuvio cloud session to lose, so nothing is ever signed out here. */
    @Suppress("UNUSED_PARAMETER")
    suspend fun signOutIfSessionInvalid(error: Throwable, source: String): Boolean = false

    private suspend fun refreshRejected(): Boolean = refreshMutex.withLock {
        try {
            SupabaseProvider.client.auth.refreshCurrentSession()
            false
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            log.w(e) { "Supabase session refresh failed" }
            e.isInvalidRefreshError()
        }
    }

    private suspend fun clearLocalSessionAfterRemoteInvalidation() {
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        runCatching {
            SupabaseProvider.client.auth.clearSession()
        }.onFailure { e ->
            log.w(e) { "Failed to clear Supabase session after remote invalidation; continuing local reset" }
        }
        resetAfterLostSession()
    }

    private suspend fun resetAfterLostSession() {
        val notice = runCatching { getString(Res.string.auth_notice_signed_out) }.getOrNull()
        AuthStorage.clearAnonymousUserId()
        validatedRemoteUserId = null
        val localCleanup = runCatching { LocalAccountDataCleaner.wipe() }
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        AuthStorage.saveFlag(KEY_SIGNED_OUT_NOTICE, true)
        _error.value = notice
        _state.value = AuthState.Unauthenticated
        localCleanup.onFailure { error ->
            log.e(error) { "Local account cleanup failed after losing the session" }
        }
    }

    suspend fun deleteAccount(): Result<Unit> = runCatching {
        _error.value = null
        SupabaseProvider.client.functions.invoke("delete-account")
        AuthStorage.saveFlag(KEY_HAD_ACCOUNT_SESSION, false)
        SupabaseProvider.client.auth.signOut()
        validatedRemoteUserId = null
        try {
            LocalAccountDataCleaner.wipe()
        } finally {
            _state.value = AuthState.Unauthenticated
        }
    }.onFailure { e ->
        log.e(e) { "Account deletion failed" }
        _error.value = e.message ?: getString(Res.string.auth_account_deletion_failed)
    }

    fun clearError() {
        _error.value = null
    }

    private fun Throwable.safeAuthErrorDescription(): String? =
        findCause<AuthRestException>()
            ?.errorDescription
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
            ?: findCause<RestException>()
                ?.description
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
}
