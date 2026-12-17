package com.sparrowwallet.mobile.electrum

import java.io.IOException
import kotlin.coroutines.CoroutineContext

/**
 * In a coroutine context holding this, a backend call the server rate-limits (HTTP 429) fails at once with a
 * [RateLimitedException] instead of waiting out the server's Retry-After. The inscription check's calls run under it,
 * so a check on a rate-limited server ends (saving what it decided) rather than keeping the server busy; the wallet's
 * own calls (sync, send) run without it and keep their retries.
 */
object NoRateLimitWait : CoroutineContext.Element, CoroutineContext.Key<NoRateLimitWait> {
    override val key: CoroutineContext.Key<*> get() = this
}

/** A call refused with HTTP 429 under [NoRateLimitWait]. */
class RateLimitedException(message: String) : IOException(message)

/**
 * Told each time a call waits out a rate limit (HTTP 429) before trying again, with the wait in seconds, so a screen
 * waiting on the call can say the server is busy instead of looking stuck. Put it in the coroutine context of the calls.
 */
class RateLimitNotice(val onWait: (seconds: Long) -> Unit) : CoroutineContext.Element {
    companion object Key : CoroutineContext.Key<RateLimitNotice>
    override val key: CoroutineContext.Key<*> get() = Key
}
