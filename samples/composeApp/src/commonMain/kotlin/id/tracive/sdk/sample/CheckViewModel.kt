package id.tracive.sdk.sample

import id.tracive.sdk.TraciveException
import id.tracive.sdk.TraciveQueryException
import id.tracive.sdk.client.TraciveClient
import id.tracive.sdk.model.AuthResult
import id.tracive.sdk.model.CheckResult
import id.tracive.sdk.model.TraciveEnvironment
import id.tracive.sdk.query.TraciveQuery
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Everything the one screen in this sample renders. */
internal data class SampleUiState(
  val phone: String = "+62",
  val qris: String = "",
  val busy: Boolean = false,
  val authorized: Boolean = false,
  val result: CheckResult? = null,
  val message: String? = null,
  val cachedEntries: Int = 0,
)

/**
 * Drives the sample screen: authorize, check, sign out, clear cache.
 *
 * Common code, so Android and iOS run this exact state machine. It owns a scope rather than
 * inheriting AndroidX's `viewModelScope`, which has no Compose Multiplatform equivalent;
 * `Dispatchers.Main` because every update it makes lands in Compose state, and the suspending SDK
 * calls move themselves off it.
 *
 * The client is a constructor parameter rather than something this class reaches for, because only
 * the platform can build one — the cache underneath it needs Keystore and `AndroidSqliteDriver` on
 * one side, Keychain and `NativeSqliteDriver` on the other.
 *
 * Worth reading for three things a partner integration has to get right, all of which are easier to
 * see here than in prose:
 * - the query is **built before** anything is sent, so bad input costs nothing (see [check]);
 * - errors are handled by *type*, not by string matching (see [describe]); and
 * - the disclaimer travels with the result and is rendered next to it, which the SDK requires of
 *   any UI built on it.
 */
internal class CheckViewModel(
  private val client: TraciveClient,
  private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Main),
) {

  private val _state =
    MutableStateFlow(
      SampleUiState(
        qris = if (client.environment == TraciveEnvironment.Sandbox) SANDBOX_QRIS else ""
      )
    )
  val state: StateFlow<SampleUiState> = _state.asStateFlow()

  val environment: TraciveEnvironment
    get() = client.environment

  init {
    scope.launch {
      _state.update {
        it.copy(
          authorized = client.oauth?.isAuthorized() == true,
          cachedEntries = client.cache.size(),
        )
      }
    }
  }

  fun onPhoneChanged(value: String) {
    _state.update { it.copy(phone = value, message = null) }
  }

  fun onQrisChanged(value: String) {
    _state.update { it.copy(qris = value, message = null) }
  }

  /**
   * Opens the consent screen and returns; the answer arrives at [handleRedirect].
   *
   * `authorize()` has exactly three answers and none of them is a grant. Null means the page is
   * open and the user is now in the Tracive app. `AppNotInstalled` means nothing was started and
   * the install page has already been opened — there is no deferred resume, so the user installs
   * Tracive and taps this again. `Failed` means the device could not open the page at all.
   *
   * Note the explicit null check on `client.oauth` before the call rather than `client.oauth?.`:
   * with a nullable result, a safe call would fold "this is Proxy mode" and "the page opened" into
   * the same null.
   */
  fun authorize() {
    val oauth = client.oauth
    if (oauth == null) {
      _state.update { it.copy(message = "Proxy mode has no OAuth flow of its own.") }
      return
    }
    launchGuarded {
      when (val start = oauth.authorize()) {
        null ->
          _state.update {
            it.copy(message = "Consent screen opened. Finish it in the Tracive app.")
          }

        AuthResult.AppNotInstalled ->
          _state.update {
            it.copy(message = "Install the Tracive app first — the install page has been opened.")
          }

        is AuthResult.Failed -> _state.update { it.copy(message = describe(start.error)) }

        else ->
          // Unreachable: authorize() returns only the three answers above. The branch exists
          // because the `when` is exhaustive and quietly dropping an outcome is how a flow ends up
          // stuck with nothing on screen.
          _state.update { it.copy(message = "Unexpected result from authorize(): $start") }
      }
    }
  }

  /**
   * Hands a redirect to the SDK and renders whatever it says.
   *
   * Called from `iOSApp.swift`'s `onOpenURL`. This is where an authorization actually succeeds,
   * including one begun by a process iOS has since killed — so the result is never discarded.
   *
   * Deliberately not [launchGuarded]: that drops the work when something else is already running,
   * and a redirect is the one thing here that must never be dropped.
   */
  fun handleRedirect(url: String) {
    scope.launch {
      when (val result = client.oauth?.handleCallback(url)) {
        // TODO(partner): not a Tracive redirect. Route it to whatever else in your app handles
        // deep links, instead of dropping it as this sample does.
        null -> Unit

        is AuthResult.Authorized ->
          _state.update {
            it.copy(
              authorized = true,
              message = "Authorized. Scopes granted: ${result.grantedScopes.joinToString()}",
            )
          }

        // Only reachable for a CONFIDENTIAL client. This sample is PUBLIC, so it never gets here.
        // TODO(partner): CONFIDENTIAL clients send result.code, result.codeVerifier and
        // result.redirectUri over TLS to your own backend, which completes the exchange with the
        // client secret. The code is single-use but is a bearer credential until redeemed, and the
        // verifier is what stops whoever intercepted the code from redeeming it.
        is AuthResult.CodeReceived ->
          _state.update {
            it.copy(message = "Authorization code received. Forward it to your own backend.")
          }

        AuthResult.Denied -> _state.update { it.copy(message = "You declined the request.") }

        // Never returned by handleCallback; the `when` is exhaustive over AuthResult.
        AuthResult.AppNotInstalled -> Unit

        is AuthResult.Failed -> _state.update { it.copy(message = describe(result.error)) }
      }
    }
  }

  fun check() = checkQuery { TraciveQuery.phone(_state.value.phone) }

  /**
   * One field takes a scanned QR payload, the sticker's NMID or a receipt's PAN. In production only
   * for a partner whose agreement covers QRIS (any other gets `UnsupportedInputType`); in the
   * sandbox every partner can try it.
   */
  fun checkQris() = checkQuery {
    val input = _state.value.qris
    val trimmed = input.trim()
    when {
      trimmed.startsWith("000201") -> TraciveQuery.qris(input)
      trimmed.startsWith("ID", ignoreCase = true) -> TraciveQuery.qrisNmid(input)
      else -> TraciveQuery.qrisPan(input)
    }
  }

  private fun checkQuery(build: () -> TraciveQuery) {
    // Validation first, and locally. A malformed identifier cannot match anything the server has,
    // but the server still bills the lookup that finds that out, so the SDK refuses to send it.
    // This is where that refusal surfaces.
    val query =
      try {
        build()
      } catch (invalid: TraciveQueryException) {
        _state.update { it.copy(message = describeQuery(invalid), result = null) }
        return
      }

    launchGuarded {
      // Deliberately no `credits()` call before this. Pre-flighting the balance doubles the request
      // count on every transaction and still races with concurrent spending; handling the 402 below
      // is both cheaper and correct.
      // TODO(partner): pass an idempotencyKey — one per logical check, reused only to retry that
      // same check. Without one the SDK will not retry a 5xx or a timeout at all, because a blind
      // retry is a request to be charged twice.
      val result = client.checkScammer(query)
      _state.update {
        it.copy(result = result, message = null, cachedEntries = client.cache.size())
      }
    }
  }

  fun signOut() {
    launchGuarded {
      client.signOut()
      // Sign-out has to clear the cache as well. The entries belong to the user who was authorised
      // when they were fetched, and on a shared device the next person must not inherit them.
      client.cache.clear()
      _state.update {
        it.copy(authorized = false, result = null, cachedEntries = 0, message = "Signed out.")
      }
    }
  }

  fun clearCache() {
    launchGuarded {
      client.cache.clear()
      _state.update { it.copy(cachedEntries = 0, message = "Cache cleared.") }
    }
  }

  private fun launchGuarded(block: suspend () -> Unit) {
    if (_state.value.busy) return
    _state.update { it.copy(busy = true, message = null) }
    scope.launch {
      try {
        block()
      } catch (cancellation: CancellationException) {
        throw cancellation
      } catch (error: TraciveException) {
        _state.update { it.copy(message = describe(error)) }
      } finally {
        _state.update { it.copy(busy = false) }
      }
    }
  }

  /**
   * Turns a typed SDK error into something a person can act on.
   *
   * Branching on the type rather than on `message` is the point. The wording of a server message is
   * not a contract and will be translated; the type is.
   */
  private fun describe(error: TraciveException): String =
    when (error) {
      // TODO(partner): send the user into your own top-up or subscription flow here, rather than
      // leaving them on a dead end.
      is TraciveException.InsufficientCredits -> "Out of credits (${error.which})."
      is TraciveException.UnsupportedInputType ->
        "This client cannot check that kind of identifier. QRIS needs an agreement that covers it."
      is TraciveException.RateLimited ->
        "Rate limited." +
          (error.retryAfter?.let { " Try again in $it." } ?: " Back off before retrying.") +
          " Pass an Idempotency-Key when you retry a check, or you may be charged twice."
      is TraciveException.GrantRevoked -> "Access was revoked. Authorize again."
      is TraciveException.ExpiredToken,
      is TraciveException.InvalidToken -> "Session expired. Authorize again."
      is TraciveException.MissingScope -> "This build did not request the scope this call needs."
      is TraciveException.DetailNotPermitted -> "This client may not request full detail."
      is TraciveException.CacheMiss -> "Nothing cached for that identifier yet."
      is TraciveException.NotImplemented -> error.message ?: "Not available in this release."
      is TraciveException.Network -> "Could not reach Tracive. Check the connection and try again."
      is TraciveException.Server -> "Tracive had a server error (${error.httpStatus})."
      else -> error.message ?: "The check failed."
    }

  private fun describeQuery(error: TraciveQueryException): String =
    when (error.reason) {
      TraciveQueryException.NOT_E164 ->
        "Enter the number in international form, e.g. +6281234567891. A local format such as " +
          "081234567891 is a different entity to the server, and looking it up would still cost a " +
          "credit."
      TraciveQueryException.QRIS_CRC_MISMATCH ->
        "This QR is not intact: it was edited or misread. Scan it again before paying."
      TraciveQueryException.QRIS_NOT_INDEXED ->
        "Only micro and small businesses' QRIS are in Tracive's reports, so this is not checked."
      else -> "That identifier cannot be looked up (${error.reason})."
    }
}

/**
 * The sandbox's HIGH QRIS, as a QR decoder returns it. Its NMID is ID9900000000201; ID9900000000203
 * answers CAUTION with the owner's right of reply.
 */
private const val SANDBOX_QRIS: String =
  "00020101021126550011ID.DANA.WWW01189360999900000201000207SBX00010303UMI51440014ID.CO.QRIS.WWW" +
    "0215ID99000000002010303UMI5204581253033605802ID5920SANDBOX SAMPLE STORE6007BANDUNG" +
    "61054011163041DFD"
