package com.smssentry.deepcheck.proxy

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.LocalDate
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** One web result from the proxy's /search (Firecrawl). Text is untrusted third-party content. */
data class WebContext(val url: String, val text: String)

data class WhoisResult(
    val creationDate: LocalDate?,
    val registrar: String?
)

class PrivacyProxyClient(
    private val baseUrl: String?,
    private val apiKey: String? = null
) {

    private val TAG = "PrivacyProxyClient"

    private val client = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .certificatePinner(
            okhttp3.CertificatePinner.Builder()
                // Live chain (checked Dec 2026): workers.dev -> Google Trust Services WE1 -> GTS Root R4.
                // The two original pins matched nothing in that chain, so every request failed TLS.
                .add("*.workers.dev", "sha256/kIdp6NNEd8wsugYyyIYFsi1ylMCED3hZbSR8ZFsa/A4=") // GTS WE1 (intermediate)
                .add("*.workers.dev", "sha256/mEflZT5enoR1FuXLgYYGqnVEoZvmf9c2bVBpiOjYQ0c=") // GTS Root R4
                // Original pins kept as backups in case Cloudflare moves workers.dev back to that CA
                .add("*.workers.dev", "sha256/jQJTbIh0grw0/1TkHSumWb+Fs0Ggogr621gT3PvPKG0=")
                .add("*.workers.dev", "sha256/5C8kvU039KouVrl52D0eZSGf4Onjo4Khs8tmyTlV3nU=")
                // ponytail: Cloudflare rotates workers.dev CAs (Let's Encrypt, GTS, SSL.com); a rotation to a
                // CA not listed here breaks all lookups again. Re-check with openssl s_client after any outage.
                .build()
        )
        .addInterceptor { chain ->
            val original = chain.request()
            val builder = original.newBuilder()
            if (!apiKey.isNullOrBlank()) {
                builder.addHeader("X-API-Key", apiKey)
            }
            chain.proceed(builder.build())
        }
        .build()

    private val json = Json { ignoreUnknownKeys = true }

    // ── Health check cache ────────────────────────────────────────────
    @Volatile
    private var lastHealthCheckTime: Long = 0L

    @Volatile
    private var lastHealthCheckResult: Boolean = false

    // ── Circuit breaker ───────────────────────────────────────────────
    // After CIRCUIT_BREAKER_THRESHOLD consecutive failures the proxy is
    // considered "open" and all calls are short-circuited for
    // CIRCUIT_BREAKER_COOLDOWN_MS to avoid hammering a broken service.
    private val consecutiveFailures = AtomicInteger(0)
    private val circuitOpenSince = AtomicLong(0L)

    companion object {
        private const val CIRCUIT_BREAKER_THRESHOLD = 3
        private const val CIRCUIT_BREAKER_COOLDOWN_MS = 5 * 60 * 1000L // 5 minutes
    }

    /**
     * Returns `true` if the circuit breaker is open (proxy is presumed down).
     * After the cooldown period the circuit transitions to half-open and the
     * next real call decides whether to re-open or close it.
     */
    private fun isCircuitOpen(): Boolean {
        if (consecutiveFailures.get() < CIRCUIT_BREAKER_THRESHOLD) return false
        val openedAt = circuitOpenSince.get()
        if (openedAt == 0L) return false
        val elapsed = System.currentTimeMillis() - openedAt
        if (elapsed >= CIRCUIT_BREAKER_COOLDOWN_MS) {
            // Cooldown expired → half-open: reset and let the next call try.
            consecutiveFailures.set(0)
            circuitOpenSince.set(0L)
            Log.d(TAG, "Circuit breaker half-open, allowing next attempt")
            return false
        }
        return true
    }

    private fun recordSuccess() {
        consecutiveFailures.set(0)
        circuitOpenSince.set(0L)
    }

    private fun recordFailure() {
        val count = consecutiveFailures.incrementAndGet()
        if (count >= CIRCUIT_BREAKER_THRESHOLD) {
            circuitOpenSince.compareAndSet(0L, System.currentTimeMillis())
            Log.w(TAG, "Circuit breaker OPEN after $count consecutive failures")
        }
    }

    suspend fun isAvailable(): Boolean {
        if (baseUrl.isNullOrBlank()) return false
        if (isCircuitOpen()) {
            Log.d(TAG, "isAvailable: circuit open, returning false")
            return false
        }

        val now = System.currentTimeMillis()
        // Cache a healthy proxy for 5 min but a failed check only for 30 s, so one blip
        // doesn't switch internet lookups off for the next several Deep Checks.
        val ttl = if (lastHealthCheckResult) 5 * 60 * 1000L else 30 * 1000L
        if (now - lastHealthCheckTime < ttl) {
            return lastHealthCheckResult
        }

        return try {
            withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url("$baseUrl/health")
                    .get()
                    .build()
                val response = client.newCall(request).execute()
                response.use {
                    val success = it.isSuccessful
                    if (it.code == 401) Log.e(TAG, "Proxy rejected the API key (401): PROXY_API_KEY does not match the worker's API_KEY secret")
                    lastHealthCheckResult = success
                    lastHealthCheckTime = now
                    if (success) recordSuccess() else recordFailure()
                    success
                }
            }
        } catch (e: SocketTimeoutException) {
            Log.w(TAG, "Health check timed out: ${e.message}")
            recordFailure()
            lastHealthCheckResult = false
            lastHealthCheckTime = now
            false
        } catch (e: UnknownHostException) {
            Log.w(TAG, "Health check DNS failure: ${e.message}")
            recordFailure()
            lastHealthCheckResult = false
            lastHealthCheckTime = now
            false
        } catch (e: IOException) {
            Log.w(TAG, "Health check I/O error: ${e.message}")
            recordFailure()
            lastHealthCheckResult = false
            lastHealthCheckTime = now
            false
        } catch (e: Exception) {
            Log.e(TAG, "Health check unexpected error", e)
            recordFailure()
            lastHealthCheckResult = false
            lastHealthCheckTime = now
            false
        }
    }

    suspend fun whois(domain: String): WhoisResult {
        if (baseUrl.isNullOrBlank()) throw IllegalStateException("Proxy not configured")
        if (isCircuitOpen()) throw IOException("Proxy circuit breaker is open — skipping request")

        return try {
            withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url("$baseUrl/whois?domain=${java.net.URLEncoder.encode(domain, "UTF-8")}")
                    .get()
                    .build()
                val response = client.newCall(request).execute()
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        throw IOException("WHOIS request failed: HTTP ${resp.code}")
                    }
                    val body = resp.body?.string() ?: throw IOException("Empty response body")
                    val result = json.decodeFromString<WhoisResponse>(body)
                    recordSuccess()
                    WhoisResult(
                        // RDAP dates are full timestamps ("2025-07-16T11:03:17.844Z"); keep the date part
                        creationDate = result.creationDate?.let {
                            try { LocalDate.parse(it.take(10)) } catch (e: Exception) { null }
                        },
                        registrar = result.registrar
                    )
                }
            }
        } catch (e: SocketTimeoutException) {
            Log.w(TAG, "WHOIS timed out for $domain: ${e.message}")
            recordFailure()
            throw IOException("WHOIS request timed out for $domain", e)
        } catch (e: UnknownHostException) {
            Log.w(TAG, "WHOIS DNS failure for $domain: ${e.message}")
            recordFailure()
            throw IOException("Cannot resolve proxy host for WHOIS", e)
        } catch (e: IOException) {
            recordFailure()
            throw e
        }
    }

    /**
     * Web search through the proxy (Firecrawl), for retrieval-augmented analysis. Sends only
     * normalized entities (link domain, brand, business sender ID), never the SMS text. The
     * worker rejects anything else. Returns an empty list when search is unavailable.
     */
    suspend fun search(domain: String?, brand: String?, senderHeader: String?): List<WebContext> {
        if (baseUrl.isNullOrBlank() || isCircuitOpen()) return emptyList()
        if (domain == null && brand == null && senderHeader == null) return emptyList()
        return try {
            withContext(Dispatchers.IO) {
                val body = json.encodeToString(SearchRequest.serializer(), SearchRequest(domain = domain, brand = brand, senderHeader = senderHeader))
                val request = Request.Builder()
                    .url("$baseUrl/search")
                    .post(body.toRequestBody("application/json".toMediaType()))
                    .build()
                // Firecrawl can take ~10s server-side, longer than the default 10s read timeout
                client.newBuilder().readTimeout(15, TimeUnit.SECONDS).build().newCall(request).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "search failed: HTTP ${resp.code}")
                        if (resp.code >= 500) recordFailure()
                        return@withContext emptyList()
                    }
                    recordSuccess()
                    json.decodeFromString<SearchResponse>(resp.body?.string().orEmpty())
                        .context.map { WebContext(it.url, it.text) }
                }
            }
        } catch (e: IOException) {
            Log.w(TAG, "search I/O error: ${e.message}")
            recordFailure()
            emptyList()
        } catch (e: Exception) {
            Log.e(TAG, "search unexpected error", e)
            emptyList()
        }
    }

    suspend fun fetchPage(url: String): String {
        if (baseUrl.isNullOrBlank()) throw IllegalStateException("Proxy not configured")
        if (isCircuitOpen()) throw IOException("Proxy circuit breaker is open — skipping request")

        return try {
            withContext(Dispatchers.IO) {
                val request = Request.Builder()
                    .url("$baseUrl/fetch-page?url=${java.net.URLEncoder.encode(url, "UTF-8")}")
                    .get()
                    .build()
                val response = client.newCall(request).execute()
                response.use { resp ->
                    if (!resp.isSuccessful) {
                        Log.w(TAG, "fetchPage failed: HTTP ${resp.code} for $url")
                        recordFailure()
                        return@withContext ""
                    }
                    recordSuccess()
                    resp.body?.string() ?: ""
                }
            }
        } catch (e: SocketTimeoutException) {
            Log.w(TAG, "fetchPage timed out for $url: ${e.message}")
            recordFailure()
            ""
        } catch (e: UnknownHostException) {
            Log.w(TAG, "fetchPage DNS failure for $url: ${e.message}")
            recordFailure()
            ""
        } catch (e: IOException) {
            Log.w(TAG, "fetchPage I/O error for $url: ${e.message}")
            recordFailure()
            ""
        } catch (e: Exception) {
            Log.e(TAG, "fetchPage unexpected error for $url", e)
            recordFailure()
            ""
        }
    }
}

@Serializable
private data class SearchRequest(
    val schemaVersion: Int = 1,
    val domain: String? = null,
    val brand: String? = null,
    val senderHeader: String? = null,
    val locale: String = "en-IN",
)

@Serializable
private data class SearchResponse(val context: List<SearchItem> = emptyList())

@Serializable
private data class SearchItem(val url: String, val text: String)

@Serializable
private data class WhoisResponse(
    val creationDate: String? = null,
    val registrar: String? = null
)
