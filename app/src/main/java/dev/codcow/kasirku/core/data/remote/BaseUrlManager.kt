package dev.codcow.kasirku.core.data.remote

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.atomic.AtomicReference

/**
 * Holds the primary and fallback API base URLs and tracks whichever one is currently active.
 * Starts on [primaryBaseUrl] on app launch and atomically switches when a failover succeeds.
 */
class BaseUrlManager(
    primaryUrl: String,
    fallbackUrls: List<String>
) {
    val primaryBaseUrl: HttpUrl = primaryUrl.toHttpUrl()
    val allBaseUrls: List<HttpUrl> = buildList {
        add(primaryBaseUrl)
        fallbackUrls.map { it.toHttpUrl() }.forEach { candidate ->
            if (none { it == candidate }) add(candidate)
        }
    }

    private val activeBaseUrl = AtomicReference(primaryBaseUrl)

    val currentBaseUrl: HttpUrl
        get() = activeBaseUrl.get()

    /**
     * Returns the configured base URL matching [url]'s host/port, or null if [url] belongs to
     * an external host (for example a third-party image CDN) that should not be rewritten.
     */
    fun matchingBaseUrl(url: HttpUrl): HttpUrl? =
        allBaseUrls.firstOrNull { candidate ->
            candidate.host.equals(url.host, ignoreCase = true) &&
                (candidate.port == url.port || (candidate.isDefaultPort() && url.isDefaultPort()))
        }

    fun fallbackCandidatesFor(attemptedBaseUrl: HttpUrl): List<HttpUrl> =
        allBaseUrls.filterNot { it == attemptedBaseUrl }

    /**
     * Switches the active base URL from [failedBaseUrl] to [workingBaseUrl] if [failedBaseUrl]
     * is still active. Returns true when this call performed the switch.
     */
    fun markActive(failedBaseUrl: HttpUrl, workingBaseUrl: HttpUrl): Boolean {
        if (failedBaseUrl == workingBaseUrl) return false
        return activeBaseUrl.compareAndSet(failedBaseUrl, workingBaseUrl)
    }

    fun resetToPrimary() {
        activeBaseUrl.set(primaryBaseUrl)
    }

    private fun HttpUrl.isDefaultPort(): Boolean = port == HttpUrl.defaultPort(scheme)
}
