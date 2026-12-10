package com.swisscom.health.des.cdr.client.config

import com.mayakapps.kache.InMemoryKache
import com.mayakapps.kache.KacheStrategy
import com.mayakapps.kache.ObjectKache
import com.swisscom.health.des.cdr.client.common.getRootestCause
import com.swisscom.health.des.cdr.client.config.auth.AuthFailureMapper
import com.swisscom.health.des.cdr.client.config.auth.AuthHttpFailure
import com.swisscom.health.des.cdr.client.config.auth.toAuthNState
import com.swisscom.health.des.cdr.client.model.RetryableHttpOperation
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.time.delay
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.springframework.beans.factory.annotation.Value
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.Bean
import org.springframework.context.annotation.Configuration
import org.springframework.core.retry.RetryListener
import org.springframework.core.retry.RetryPolicy
import org.springframework.core.retry.RetryState
import org.springframework.core.retry.RetryTemplate
import org.springframework.core.retry.Retryable
import org.springframework.http.HttpStatus
import java.io.IOException
import java.net.Authenticator
import java.net.PasswordAuthentication
import java.net.Proxy
import java.nio.file.Path
import java.time.Duration
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.TimeUnit
import kotlin.io.path.fileSize
import kotlin.io.path.name
import kotlin.time.TimeSource.Monotonic.ValueTimeMark

private val logger = KotlinLogging.logger {}

/**
 * A Spring configuration class for creating and configuring beans used by the CDR client.
 */
@Suppress("TooManyFunctions")
@Configuration
internal class CdrClientContext {
    private val authFailureMapper = AuthFailureMapper()

    @Bean(name = ["cdrClientInstanceId"])
    fun cdrClientInstanceId(): UUID = UUID.randomUUID()

    @Bean(name = ["inProgressUploads"])
    fun inProgressUploads(): ConcurrentMap<Job, ValueTimeMark> = ConcurrentHashMap()

    /**
     * Limits the number of concurrent upload jobs across all upload schedulers. The semaphore is fair, so
     * documents get uploaded roughly in the order in which the schedulers queue them for upload.
     */
    @Bean(name = ["cdrUploadsGuard"])
    fun cdrUploadsGuard(config: CdrClientConfig): Semaphore = Semaphore(config.pushThreadPoolSize)

    /**
     * Configures system-wide proxy authenticator for Nimbus JWT HTTP client.
     * This is required because Nimbus uses Java's built-in HttpURLConnection which relies on
     * the system-wide Authenticator for proxy authentication.
     */
    @Bean(name = ["systemProxyAuthenticator"])
    fun systemProxyAuthenticator(proxyCredentials: ProxyCredentials?): Authenticator {
        val auth = object : Authenticator() {
            override fun getPasswordAuthentication(): PasswordAuthentication? {
                return if (requestorType == RequestorType.PROXY && proxyCredentials != null) {
                    logger.debug { "Providing proxy authentication for '${requestingHost}:${requestingPort}'" }
                    PasswordAuthentication(
                        proxyCredentials.username.value,
                        proxyCredentials.password.value.toCharArray()
                    )
                } else {
                    null
                }
            }
        }
        Authenticator.setDefault(auth)
        if (proxyCredentials != null) {
            logger.info { "Configured system-wide proxy authenticator for user: '${proxyCredentials.username.value}'" }
        } else {
            logger.debug { "No proxy credentials configured for system-wide authenticator" }
        }
        return auth
    }

    /**
     * Creates and returns an instance of the OkHttpClient.
     *
     * @param builder The OkHttpClient.Builder used to build the client.
     * @return The fully constructed OkHttpClient.
     */
    @Bean
    @Suppress("LongParameterList", "NestedBlockDepth")
    fun okHttpClient(
        builder: OkHttpClient.Builder,
        oAuth2AuthNService: OAuth2AuthNService,
        @Value($$"${client.connection-timeout-ms}") timeout: Long,
        @Value($$"${client.read-timeout-ms}") readTimeout: Long,
        proxy: Proxy?,
        proxyCredentials: ProxyCredentials?
    ): OkHttpClient =
        builder
            .connectTimeout(timeout, TimeUnit.MILLISECONDS).readTimeout(readTimeout, TimeUnit.MILLISECONDS)
            .apply {
                if (proxy != null) {
                    proxy(proxy)
                    logger.info { "OkHttp configured to use an HTTP proxy" }

                    if (proxyCredentials != null) {
                        val username = proxyCredentials.username.value
                        val password = proxyCredentials.password.value
                        if (username.isNotBlank() && password.isNotBlank()) {
                            proxyAuthenticator { _, response ->
                                val credential = okhttp3.Credentials.basic(username, password)
                                response.request.newBuilder()
                                    .header("Proxy-Authorization", credential)
                                    .build()
                            }
                            logger.info { "Configured OkHttp with proxy authentication" }
                        }
                    }
                }
            }
            .addInterceptor { chain -> authenticateRequest(chain, oAuth2AuthNService) }
            .addInterceptor { chain ->
                val response: Response = chain.proceed(chain.request())

                if (response.code == HttpStatus.UNAUTHORIZED.value() || response.code == HttpStatus.FORBIDDEN.value()) {
                    oAuth2AuthNService.forceReauthentication(
                        "downstream API returned ${response.code} for ${chain.request().method} ${chain.request().url.encodedPath}"
                    )
                }

                @Suppress("MagicNumber")
                if (response.code in 500..599) {
                    throw HttpServerErrorException(
                        message = "Received error status code '${response.code}'.",
                        statusCode = response.code,
                        responseBody = response.body.string()
                    )
                }

                response
            }
            .build()

    private fun successProceeding(chain: Interceptor.Chain, accessToken: String): Response {
        return chain
            .request()
            .newBuilder()
            .run {
                header("Authorization", "Bearer $accessToken")
                build()
            }.let { authenticatedRequest ->
                chain.proceed(authenticatedRequest)
            }
    }

    private fun authFailureResponse(chain: Interceptor.Chain, failure: AuthHttpFailure): Response {
        return Response.Builder()
            .request(chain.request())
            .protocol(Protocol.HTTP_1_1)
            .code(failure.status.value())
            .message(failure.message)
            .body(
                failure.body
                    .toResponseBody("text/plain".toMediaType())
            )
            .build()
            .also {
                logger.warn { "Returning synthetic auth failure response with status ${failure.status.value()}" }
            }
    }

    private fun authenticateRequest(
        chain: Interceptor.Chain,
        oAuth2AuthNService: OAuth2AuthNService,
    ): Response {
        val snapshot = oAuth2AuthNService.currentStateSnapshot()
        val authNResponse = snapshot.response
        return authFailureMapper.map(authNResponse)
            ?.let { failure ->
                authFailureResponse(chain, failure)
                    .also {
                        logger.warn {
                            "Blocking outbound request because auth state is '${authNResponse.toAuthNState()}'"
                        }
                    }
            }
            ?: run {
                val accessToken = requireNotNull(snapshot.activeAccessToken) {
                    "Authenticated snapshot is missing an access token"
                }
                successProceeding(chain, accessToken)
            }
    }

    /**
     * Creates and returns an instance of the OkHttpClient.Builder if one does not already exist.
     *
     * @return The OkHttpClient.Builder instance.
     */
    @Bean
    @ConditionalOnMissingBean
    fun okHttpClientBuilder(): OkHttpClient.Builder? {
        return OkHttpClient.Builder()
    }


    /**
     * Creates a coroutine dispatcher for blocking I/O operations with limited parallelism.
     *
     * Note: As we use the non-blocking `delay()` to wait for the file-size-growth test and
     * to wait in case a re-try of an upload is required, a lot more files than the configured
     * thread pool size can be enrolled in the upload process at the same time. Only the
     * blocking i/o operations are limited to the configured thread pool size.
     */
    @Bean(name = ["limitedParallelismCdrUploadsDispatcher"])
    fun limitedParallelCdrUploadsDispatcher(config: CdrClientConfig): CoroutineDispatcher {
        return Dispatchers.IO.limitedParallelism(config.pushThreadPoolSize)
    }

    /**
     * Creates a coroutine dispatcher for blocking I/O operations with limited parallelism.
     */
    @Bean(name = ["limitedParallelismCdrDownloadsDispatcher"])
    fun limitedParallelCdrDownloadsDispatcher(config: CdrClientConfig): CoroutineDispatcher {
        return Dispatchers.IO.limitedParallelism(config.pullThreadPoolSize)
    }

    /**
     * Creates a cache to store fully qualified file names of files that are currently being processed
     * to avoid a race condition between processing files by the polling and event trigger processes.
     */
    @Bean
    fun processingInProgressCache(config: CdrClientConfig): ObjectKache<String, Path> =
        SynchronizedObjectKache(
            InMemoryKache(maxSize = config.filesInProgressCacheSize.toBytes())
            {
                strategy = KacheStrategy.LRU
                onEntryRemoved = { evicted: Boolean, key: String, _: Path, _: Path? ->
                    if (evicted) {
                        logger.warn {
                            "The file object with key '$key' has been evicted from the processing cache because the capacity limit of the cache " +
                                    "has been reached; this indicates a very large number of files in the source directories that cannot be processed. " +
                                    "Please investigate. "
                        }
                    }
                }
            }
        )

    /**
     * Creates and returns a spring retry-template that retries on IOExceptions up to three times before bailing out.
     */
    @Bean(name = ["retryIoAndServerErrors"])
    fun retryIOExceptionsAndServerErrorsTemplate(
        @Value($$"${client.retry-template.retries}")
        retries: Long,
        @Value($$"${client.retry-template.initial-delay}")
        initialDelay: Duration,
        @Value($$"${client.retry-template.multiplier}")
        multiplier: Double,
        @Value($$"${client.retry-template.max-delay}")
        maxDelay: Duration
    ): RetryTemplate = RetryPolicy.builder()
        .maxRetries(retries) // 1 initial attempt + retries
        .delay(initialDelay)
        .multiplier(multiplier)
        .maxDelay(maxDelay)
        .includes(IOException::class.java, HttpServerErrorException::class.java)
        .build().let { policy ->
            RetryTemplate(policy)
        }.apply {
            retryListener = object : RetryListener {
                override fun onRetryableExecution(retryPolicy: RetryPolicy, retryable: Retryable<*>, retryState: RetryState) {
                    when (retryable) {
                        is RetryableHttpOperation<*> -> if (!retryState.isSuccessful) logFailedHttpOperation(retryable, retryState)
                        else -> if (!retryState.isSuccessful) logger.debug { "Retrying operation '${retryable::class.java.simpleName}'" }
                    }
                }

                private fun logFailedHttpOperation(retryable: RetryableHttpOperation<*>, retryState: RetryState) {
                    if (retryState.retryCount > 0) {
                        logger.debug {
                            "Operation '${retryable.name}' targeting '${retryable.url}' has failed; exception: " +
                                    "'${retryState.lastException.let { getRootestCause(it)::class.java }}'; message: '${retryState.lastException.message}'"
                        }
                        logger.info {
                            "Retry attempt '#${retryState.retryCount}' of operation '${retryable.name}' targeting '${retryable.url}'"
                        }
                    }
                }
            }
        }


    @Bean
    @ConditionalOnProperty(prefix = "client", name = ["file-busy-test-strategy"], havingValue = "FILE_SIZE_CHANGED")
    fun fileSizeChanged(@Value($$"${client.file-size-busy-test-interval:PT0.25S}") testInterval: Duration): FileBusyTester =
        require(!testInterval.isZero && !testInterval.isNegative).run {
            FileBusyTester.FileSizeChanged(testInterval)
                .also { logger.info { "Using file-busy-test strategy 'FILE_SIZE_CHANGED', sampling file at interval '$testInterval'" } }
        }

    @Bean
    @ConditionalOnProperty(prefix = "client", name = ["file-busy-test-strategy"], havingValue = "ALWAYS_BUSY")
    fun alwaysBusyFileTester(): FileBusyTester = FileBusyTester.AlwaysBusy.also { logger.info { "Using file-busy-test strategy 'ALWAYS_BUSY'" } }

    @Bean
    @ConditionalOnProperty(prefix = "client", name = ["file-busy-test-strategy"], havingValue = "NEVER_BUSY")
    fun neverBusyFileTester(): FileBusyTester = FileBusyTester.NeverBusy.also { logger.info { "Using file-busy-test strategy 'NEVER_BUSY'" } }

    @Bean
    @ConditionalOnMissingBean(FileBusyTester::class)
    fun defaultBusyFileTester(): FileBusyTester =
        FileBusyTester.NeverBusy.also { logger.warn { "No file-busy-test strategy defined, defaulting to 'NEVER_BUSY'" } }

    @Bean
    fun osInformation(): String {
        val osName = System.getProperty("os.name") ?: "Unknown"
        val osVersion = System.getProperty("os.version") ?: "Unknown"
        val osArch = System.getProperty("os.arch") ?: "Unknown"

        return buildString {
            append(osName)
            if (osVersion.isNotBlank() && osVersion != "Unknown") {
                append(" ")
                append(osVersion)
            }
            if (osArch.isNotBlank() && osArch != "Unknown") {
                append(" (")
                append(osArch)
                append(")")
            }
        }
    }

}

internal class HttpServerErrorException(message: String, val statusCode: Int, val responseBody: String) : RuntimeException(message, null, false, false) {
    override fun toString(): String {
        return "HttpServerErrorException(statusCode='$statusCode', responseBody='$responseBody', message='${message}')"
    }
}

internal class WrongCredentialsException(message: String) : RuntimeException(message, null, false, false)


sealed interface FileBusyTester {
    suspend fun isBusy(file: Path): Boolean

    object NeverBusy : FileBusyTester {
        override suspend fun isBusy(file: Path): Boolean = false
    }

    // Only useful for testing
    object AlwaysBusy : FileBusyTester {
        override suspend fun isBusy(file: Path): Boolean = true
    }

    class FileSizeChanged(private val testInterval: Duration) : FileBusyTester {
        override suspend fun isBusy(file: Path): Boolean = runCatching {
            logger.debug { "'${file.name}' busy state check..." }
            val startSize = file.fileSize()
            delay(testInterval)
            val endSize = file.fileSize()
            (startSize != endSize).also { logger.debug { "'${file.name}' busy state: '$it'; start size: '$startSize', end size: '$endSize'" } }
        }.fold(
            onSuccess = { it },
            onFailure = { t: Throwable ->
                when (t) {
                    is IOException -> {
                        logger.warn { "Failed to determine file size for file '$file': ${t.message}" }
                        false
                    }

                    else -> throw t
                }
            }
        )
    }

}

/**
 * Wrapper for proxy username-password credentials.
 */
internal data class ProxyCredentials(
    val username: ProxyUsername,
    val password: ProxyPassword,
)

/**
 * A coroutine-safe wrapper for an [ObjectKache] that synchronizes access using a Mutex.
 * This is a workaround as it seems the Kache project is dead and our
 * [bug report](https://github.com/MayakaApps/Kache/issues/401) about concurrency issues
 * is not going to be addressed any time soon.
 *
 * Synchronized functions are
 * * [ObjectKache.put]
 * * [ObjectKache.get]
 * * [ObjectKache.remove]
 *
 * All other functions are directly delegated to the underlying [ObjectKache] instance
 * and are not synchronized.
 *
 */
private class SynchronizedObjectKache<K : Any, V : Any>(private val delegate: ObjectKache<K, V>) : ObjectKache<K, V> by delegate {

    private val mutex = Mutex()

    override suspend fun put(key: K, value: V): V? =
        mutex.withLock {
            delegate.put(key, value)
        }

    override suspend fun get(key: K): V? =
        mutex.withLock {
            delegate.get(key)
        }

    override suspend fun remove(key: K): V? =
        mutex.withLock {
            delegate.remove(key)
        }

}
