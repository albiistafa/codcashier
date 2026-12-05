package dev.codcow.kasirku.core.data.remote

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Request
import okhttp3.Response
import java.io.IOException

/**
 * Rewrites API requests to [BaseUrlManager.currentBaseUrl] and transparently fails over to
 * fallback base URLs when the active host cannot be reached or returns an upstream failure.
 * Once a fallback succeeds, it becomes the active base URL for subsequent requests.
 */
class BaseUrlFailoverInterceptor(
    private val baseUrlManager: BaseUrlManager,
    private val onFailover: (from: HttpUrl, to: HttpUrl, reason: String) -> Unit = { _, _, _ -> }
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        val originalRequest = chain.request()
        val matchedOrigin = baseUrlManager.matchingBaseUrl(originalRequest.url)
            ?: return chain.proceed(originalRequest)

        val isApiPath = originalRequest.url.encodedPath
            .removePrefix(matchedOrigin.encodedPath.trimEnd('/'))
            .startsWith("/api/")
        val attemptedBaseUrl = baseUrlManager.currentBaseUrl
        val initialRequest = originalRequest.withBaseUrl(fromBase = matchedOrigin, toBase = attemptedBaseUrl)

        var primaryError: IOException? = null
        var primaryResponse: Response? = null

        try {
            val response = chain.proceed(initialRequest)
            if (!shouldFailoverResponse(response, originalRequest.method, isApiPath)) {
                return response
            }
            primaryResponse = response
        } catch (e: IOException) {
            if (chain.call().isCanceled()) throw e
            primaryError = e
        }

        // One-shot streaming bodies cannot be replayed after the first attempt consumed them
        if (initialRequest.body?.isOneShot() == true) {
            primaryResponse?.let { return it }
            throw primaryError!!
        }

        val fallbacks = baseUrlManager.fallbackCandidatesFor(attemptedBaseUrl)
        if (fallbacks.isEmpty()) {
            primaryResponse?.let { return it }
            throw primaryError!!
        }

        val failureReason = primaryError?.let { "${it.javaClass.simpleName}: ${it.message}" }
            ?: "HTTP ${primaryResponse?.code}"
        // OkHttp 4.x requires closing the previous response before issuing another proceed() on the call
        primaryResponse?.close()

        var lastResponse: Response? = null
        var lastError: IOException? = primaryError

        for (fallbackBaseUrl in fallbacks) {
            if (chain.call().isCanceled()) {
                lastResponse?.close()
                throw lastError ?: IOException("Canceled")
            }

            val fallbackRequest = originalRequest.withBaseUrl(fromBase = matchedOrigin, toBase = fallbackBaseUrl)
            try {
                lastResponse?.close()
                lastResponse = null
                val response = chain.proceed(fallbackRequest)
                if (!shouldFailoverResponse(response, originalRequest.method, isApiPath)) {
                    if (baseUrlManager.markActive(failedBaseUrl = attemptedBaseUrl, workingBaseUrl = fallbackBaseUrl)) {
                        onFailover(attemptedBaseUrl, fallbackBaseUrl, failureReason)
                    }
                    return response
                }
                lastResponse = response
            } catch (e: IOException) {
                if (chain.call().isCanceled()) throw e
                if (primaryError != null) {
                    primaryError.addSuppressed(e)
                } else {
                    lastError = e
                }
            }
        }

        lastResponse?.let { return it }
        throw lastError ?: IOException("All base URLs failed ($failureReason)")
    }

    internal fun shouldFailoverResponse(response: Response, method: String, isApiPath: Boolean): Boolean {
        val code = response.code
        val isSafeMethod = method.equals("GET", ignoreCase = true) || method.equals("HEAD", ignoreCase = true)

        if (code == 502 || code == 503 || code == 504 || code in 520..530) return true
        if (code == 500 && isSafeMethod) return true

        // /api/ endpoints return JSON or PDF, never an HTML page from an expired/parked host
        val isHtml = response.header("Content-Type")?.startsWith("text/html", ignoreCase = true) == true
        if (isApiPath && isHtml && (code != 500 || isSafeMethod)) return true

        return false
    }

    private fun Request.withBaseUrl(fromBase: HttpUrl, toBase: HttpUrl): Request {
        val rewrittenUrl = rewriteUrl(url, fromBase, toBase)
        if (rewrittenUrl == url) return this
        return newBuilder()
            .url(rewrittenUrl)
            .removeHeader("Host") // let OkHttp derive Host from the rewritten URL
            .build()
    }

    companion object {
        internal fun rewriteUrl(original: HttpUrl, fromBase: HttpUrl, toBase: HttpUrl): HttpUrl {
            val builder = original.newBuilder()
                .scheme(toBase.scheme)
                .host(toBase.host)
                .port(toBase.port)

            val fromPrefix = fromBase.encodedPath.trimEnd('/')
            val toPrefix = toBase.encodedPath.trimEnd('/')
            if (fromPrefix != toPrefix) {
                val currentPath = original.encodedPath
                val relativePath = when {
                    fromPrefix.isEmpty() -> currentPath
                    currentPath == fromPrefix -> "/"
                    currentPath.startsWith("$fromPrefix/") -> currentPath.removePrefix(fromPrefix)
                    else -> currentPath
                }
                val combined = "$toPrefix$relativePath".ifEmpty { "/" }
                builder.encodedPath(if (combined.startsWith("/")) combined else "/$combined")
            }
            return builder.build()
        }
    }
}
