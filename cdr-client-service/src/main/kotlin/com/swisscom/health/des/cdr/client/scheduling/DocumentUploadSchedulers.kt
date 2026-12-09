package com.swisscom.health.des.cdr.client.scheduling

import com.mayakapps.kache.ObjectKache
import com.swisscom.health.des.cdr.client.LogCorrelation
import com.swisscom.health.des.cdr.client.config.CdrClientConfig
import com.swisscom.health.des.cdr.client.config.FileBusyTester
import com.swisscom.health.des.cdr.client.config.effectiveSourceFolders
import com.swisscom.health.des.cdr.client.config.getConnectorBySourceFolder
import com.swisscom.health.des.cdr.client.handler.RetryUploadFileHandling
import com.swisscom.health.des.cdr.client.handler.SchedulingValidationService
import com.swisscom.health.des.cdr.client.model.UploadOutcome
import com.swisscom.health.des.cdr.client.xml.DocumentMetaData
import com.swisscom.health.des.cdr.client.xml.extractDocumentMetaData
import io.github.irgaly.kfswatch.KfsDirectoryWatcher
import io.github.irgaly.kfswatch.KfsDirectoryWatcherEvent
import io.github.irgaly.kfswatch.KfsEvent
import io.github.oshai.kotlinlogging.KotlinLogging
import jakarta.annotation.PostConstruct
import jakarta.annotation.PreDestroy
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.time.delay
import kotlinx.coroutines.time.withTimeoutOrNull
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty
import org.springframework.context.annotation.DependsOn
import org.springframework.context.annotation.Profile
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.time.Duration
import java.util.Objects.isNull
import java.util.UUID
import java.util.concurrent.ConcurrentMap
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlin.io.path.absolute
import kotlin.io.path.absolutePathString
import kotlin.io.path.extension
import kotlin.io.path.isRegularFile
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlin.time.TimeSource.Monotonic.ValueTimeMark
import kotlin.time.toKotlinDuration

private val logger = KotlinLogging.logger {}

@Component
internal class GracefulShutdownHandler(
    private val inProgressUploads: ConcurrentMap<Job, ValueTimeMark>
) {

    @PreDestroy
    private fun waitForActiveUploads() = runBlocking {
        withContext(NonCancellable) {
            logger.info { "Waiting for '${inProgressUploads.size}' upload jobs to complete..." }
            val success: Unit? = withTimeoutOrNull(Duration.ofSeconds(GRACEFUL_SHUTDOWN_TIMEOUT_SECONDS)) { inProgressUploads.keys.joinAll() }
            if (success == null) {
                logger.warn { "Timeout while waiting for upload jobs to complete; check the client source directories for orphaned `.upload` files." }
            } else {
                logger.info { "All live upload jobs have completed." }
            }
        }
    }

    internal companion object {
        // The rationale for the current timeout value: The Windows Service Control Manager (SCM) waits 30 seconds for a service to stop before erroring out.
        // A Windows shutdown will wait for five seconds before forcing a service to stop.
        // The timeouts applied during MSIX app auto-updates are not documented (according to Claude), so we hope the SCM timeouts apply. To make sure the
        // update process does not fail due to an SCM error, we keep the timeout for graceful shutdown of the upload jobs well below 20 seconds. The
        // watchdog service adds another five seconds of margin to our timeout, and then still has to kill the cdr-client-service process and shut itself down,
        // all within the 30-second window.
        const val GRACEFUL_SHUTDOWN_TIMEOUT_SECONDS = 15L
    }

}

@Service
@DependsOn("uploadStartupPreparation")
@Profile("!noEventTriggerUploadScheduler")
@ConditionalOnProperty(prefix = "client", name = ["file-synchronization-enabled"])
@Suppress("LongParameterList")
internal class EventTriggerUploadScheduler(
    private val config: CdrClientConfig,
    private val schedulingValidationService: SchedulingValidationService,
    @Qualifier("limitedParallelismCdrUploadsDispatcher")
    cdrUploadsDispatcher: CoroutineDispatcher,
    retryUploadFileHandling: RetryUploadFileHandling,
    processingInProgressCache: ObjectKache<String, Path>,
    fileBusyTester: FileBusyTester,
    @Qualifier("inProgressUploads")
    inProgressUploads: ConcurrentMap<Job, ValueTimeMark>,
    @Qualifier("cdrUploadsGuard")
    uploadGuard: Semaphore,
) : BaseUploadScheduler(
    config = config,
    retryUploadFileHandling = retryUploadFileHandling,
    cdrUploadsDispatcher = cdrUploadsDispatcher,
    processingInProgressCache = processingInProgressCache,
    fileBusyTester = fileBusyTester,
    inProgressUploads = inProgressUploads,
    uploadGuard = uploadGuard,
) {
    // NOTE: The scheduled tasks are racing the Spring Boot/integration tests; we need to give the tests enough time to update the client configuration
    // for the test scenario before the scheduled tasks start; the shorter we make the initial delay, the higher the likelihood that the tests fail.
    @Scheduled(initialDelay = DEFAULT_INITIAL_DELAY_MILLIS, fixedDelay = DEFAULT_RESTART_DELAY_MILLIS, timeUnit = TimeUnit.MILLISECONDS)
    suspend fun launchFileWatcher(): Unit = runCatching {
        if (schedulingValidationService.isSchedulingAllowed) {
            logger.info { "Starting file watcher process..." }
            config.customer.forEach { connector ->
                logger.info { "Watching source directories for connector '${connector.connectorId}': '${connector.effectiveSourceFolders}'" }
            }

            coroutineScope {
                launch(Dispatchers.Default) {
                    KfsDirectoryWatcher(scope = this).run {
                        uploadFiles(watchForNewFilesToUpload(this))
                    }
                }
            }
        }
    }.fold(
        onSuccess = { },
        onFailure = { t: Throwable ->
            when (t) {
                is CancellationException -> logger.info { "Shutting down file watcher task." }.also { throw t }
                else -> {
                    logger.error { "File watcher process terminated with error: $t" }
                    logger.info { "Restarting file watcher process in $DEFAULT_RESTART_DELAY_SECONDS seconds..." }
                }
            }
        }
    )

    private suspend fun watchForNewFilesToUpload(watcher: KfsDirectoryWatcher): Flow<Pair<Path, String>> {
        val sourceDirectories: List<Path> = config.customer.flatMap { it.effectiveSourceFolders.values.flatten().distinct() }

        addWatchedPaths(watcher, sourceDirectories)

        return watcher.onEventFlow
            .onCompletion { error: Throwable? ->
                when (error) {
                    !is CancellationException -> logger.error {
                        "File system event flow terminated${if (error != null) " with error: '${error::class}'; message: '${error.message}'" else "."}"
                    }

                    else -> logger.debug { "File system event flow terminated." }
                }
            }
            .map { event: KfsDirectoryWatcherEvent -> event to UUID.randomUUID().toString() }
            .filter { (event: KfsDirectoryWatcherEvent, traceId) ->
                withContext(LogCorrelation.contextElement(traceId)) {
                    when (event.event) {
                        KfsEvent.Create -> true.also {
                            logger.debug { "file created: '${Path.of(event.targetDirectory, event.path).absolute()}'" }
                        }

                        KfsEvent.Delete -> false.also {
                            logger.debug { "file deleted: '${Path.of(event.targetDirectory, event.path).absolute()}'; ignored, was probably us" }
                        }

                        KfsEvent.Modify -> false.also {
                            logger.debug { "file modified: '${Path.of(event.targetDirectory, event.path).absolute()}'; who's messing?" }
                        }
                    }
                }
            }
            .map { (event: KfsDirectoryWatcherEvent, traceId) ->
                Path.of(event.targetDirectory, event.path).absolute() to traceId
            }
    }

    private suspend fun addWatchedPaths(watcher: KfsDirectoryWatcher, paths: List<Path>): Unit =
        paths.forEach { path ->
            watcher.add(path.absolutePathString())
        }

}

@Service
@DependsOn("uploadStartupPreparation")
@Profile("!noPollingUploadScheduler")
@ConditionalOnProperty(prefix = "client", name = ["file-synchronization-enabled"])
@Suppress("LongParameterList")
internal class PollingUploadScheduler(
    private val config: CdrClientConfig,
    private val schedulingValidationService: SchedulingValidationService,
    @Qualifier("limitedParallelismCdrUploadsDispatcher")
    cdrUploadsDispatcher: CoroutineDispatcher,
    retryUploadFileHandling: RetryUploadFileHandling,
    processingInProgressCache: ObjectKache<String, Path>,
    fileBusyTester: FileBusyTester,
    @Qualifier("inProgressUploads")
    inProgressUploads: MutableMap<Job, ValueTimeMark>,
    @Qualifier("cdrUploadsGuard")
    uploadGuard: Semaphore,
) : BaseUploadScheduler(
    config = config,
    retryUploadFileHandling = retryUploadFileHandling,
    cdrUploadsDispatcher = cdrUploadsDispatcher,
    processingInProgressCache = processingInProgressCache,
    fileBusyTester = fileBusyTester,
    inProgressUploads = inProgressUploads,
    uploadGuard = uploadGuard,
) {


    // NOTE: The scheduled tasks are racing the Spring Boot/integration tests; we need to give the tests enough time to update the client configuration
    // for the test scenario before the scheduled tasks start; the shorter we make the initial delay, the higher the likelihood that the tests fail.
    @Scheduled(initialDelay = DEFAULT_INITIAL_DELAY_MILLIS, fixedDelay = DEFAULT_RESTART_DELAY_MILLIS, timeUnit = TimeUnit.MILLISECONDS)
    suspend fun launchFilePoller(): Unit = runCatching {
        if (schedulingValidationService.isSchedulingAllowed) {
            logger.info { "Starting directory polling process..." }
            config.scheduleDelay.toString().substring(2).replace("""(\d[HMS])(?!$)""".toRegex(), "$1 ").lowercase().let { humanReadableDelay ->
                config.customer.forEach { connector ->
                    logger.info {
                        "Polling source directory every '$humanReadableDelay' for connector " +
                                "'${connector.connectorId}': '${connector.effectiveSourceFolders.values.flatten().distinct()}'"
                    }
                }
            }
            coroutineScope {
                withContext(Dispatchers.Default) {
                    val fileFlow = pollForNewFilesToUpload(this)
                    launch {
                        uploadFiles(fileFlow)
                    }
                }
            }
        }
    }.fold(
        onSuccess = { },
        onFailure = { t: Throwable ->
            when (t) {
                is CancellationException -> logger.info { "Shutting down file polling task." }.also { throw t }
                else -> {
                    logger.error { "Directory polling process terminated with error: $t" }
                    logger.info { "Restarting directory polling process in $DEFAULT_RESTART_DELAY_SECONDS seconds..." }
                }
            }
        }
    )

    private fun pollForNewFilesToUpload(scope: CoroutineScope): Flow<Pair<Path, String>> =
        flow {
            while (true) {
                config.customer
                    .asSequence()
                    .onEach { connector ->
                        LogCorrelation.withNewTraceId {
                            logger.debug { "Polling source directories for files: ${connector.effectiveSourceFolders.values.flatten().distinct()}" }
                        }
                    }
                    .flatMap { connector ->
                        connector.effectiveSourceFolders.values
                            // note: distinct() and sortedBy() are stateful operations; so even though IntelliJ thinks
                            // I should work with sequences, I doubt there is anything to be gained by that
                            .asSequence()
                            .flatten()
                            .distinct()
                            .flatMap { dir ->
                                dir.listDirectoryEntries()
                            }
                            .sortedBy {
                                // creation timestamp is not always available; e.g. NFSv3 has no support for it and with newer protocol versions
                                // support depends on the client/server; it seems the JDK falls back to the last modified timestamp if creation
                                // timestamp is not available
                                Files.readAttributes(it, BasicFileAttributes::class.java).creationTime()
                            }
                            .map { path -> path to UUID.randomUUID().toString() }
                    }.forEach { (path, traceId) ->
                        emit(path.absolute() to traceId)
                    }
                logger.debug { "Next poll in '${config.scheduleDelay}'" }
                delay(config.scheduleDelay)
            }
        }
            .onCompletion { error: Throwable? ->
                // `shareIn()` makes this a hot flow which never terminates unless an error occurs, or it is explicitly canceled
                when (error) {
                    !is CancellationException -> logger.error {
                        "File system polling flow terminated${if (error != null) " with error: '${error::class}'; message: '${error.message}'" else "."}"
                    }

                    else -> logger.debug { "File system polling flow terminated." }
                }
            }
            .buffer(capacity = 100, onBufferOverflow = BufferOverflow.SUSPEND)
            .shareIn(
                scope = scope,
                started = SharingStarted.Lazily,
                replay = 0,
            )

}

internal abstract class BaseUploadScheduler(
    private val config: CdrClientConfig,
    private val retryUploadFileHandling: RetryUploadFileHandling,
    @param:Qualifier("limitedParallelismCdrUploadsDispatcher")
    private val cdrUploadsDispatcher: CoroutineDispatcher,
    private val processingInProgressCache: ObjectKache<String, Path>,
    private val fileBusyTester: FileBusyTester,
    private val inProgressUploads: MutableMap<Job, ValueTimeMark>,
    private val uploadGuard: Semaphore,
) {

    private val permitTimeout = (config.retryDelay.reduceOrNull { acc, duration -> acc + duration }?.toKotlinDuration() ?: 1.seconds) + 1.minutes

    @PostConstruct
    private fun logCalculatedPermitTimeout() {
        logger.info { "Calculated permit timeout for upload guard: '$permitTimeout'" }
    }

    @Suppress("LongMethod", "CyclomaticComplexMethod")
    protected suspend fun uploadFiles(pathFlow: Flow<Pair<Path, String>>): Unit = coroutineScope {
        pathFlow
            .filter { (fileOrDir: Path, traceId: String) ->
                withContext(LogCorrelation.contextElement(traceId)) {
                    logger.debug {
                        "new item '${fileOrDir.name}' in '['${fileOrDir.parent}']' ; file ${
                            if (fileOrDir.isRegularFile(NOFOLLOW_LINKS)) "is"
                            else "is not"
                        } a regular file and will be ${
                            if (fileOrDir.isRegularFile(NOFOLLOW_LINKS)) "processed" else "ignored"
                        }"
                    }
                    fileOrDir.isRegularFile(NOFOLLOW_LINKS)
                }
            }
            .filter { (file: Path, traceId: String) ->
                withContext(LogCorrelation.contextElement(traceId)) {
                    logger.debug {
                        "new file '${file.name}' in '${file.parent}' ; file ${
                            if (file.extension.equals(EXTENSION_XML, ignoreCase = true)) "ends"
                            else "does not end"
                        } with '.$EXTENSION_XML' and will be ${
                            if (file.extension.equals(EXTENSION_XML, ignoreCase = true)) "processed" else "ignored"
                        }"
                    }
                    file.extension.equals(EXTENSION_XML, ignoreCase = true)
                }
            }
            .filter { (file: Path, traceId: String) ->
                withContext(LogCorrelation.contextElement(traceId)) {
                    isNull(processingInProgressCache.put(file.absolutePathString(), file))
                        .also { isNotProcessing ->
                            if (!isNotProcessing) {
                                logger.info { "file '${file.name}' in '${file.parent}' is already being processed; ignoring" }
                            }
                        }
                }
            }
            .onEach { (file: Path, traceId) ->
                withContext(LogCorrelation.contextElement(traceId)) {
                    logger.info { "acquiring lock to enqueue '${file}' for upload" }
                }

                // Limit the number of concurrent uploads. The permit is acquired here, in the flow, rather than inside the upload job. Acquiring the permit
                // before launching the job should ensure that documents get uploaded roughly in the order in which they are emitted into the flow (for the
                // polling scheduler: oldest to newest per connector). The permit is released when the upload job completes.
                withTimeoutOrNull(permitTimeout) {
                    uploadGuard.acquire()
                }
                // TODO: the exception thrown will "kill" the flow, but it will be restarted by the scheduled task, which is unlikely
                //   to fix the situation; should we shut down the client service instead?
                    ?: error("Could not acquire upload permit for '$file' within ${permitTimeout}; possible permit leak")

                withContext(LogCorrelation.contextElement(traceId)) {
                    logger.info { "enqueuing '${file}' for upload" }
                }

                val job: Job = this@coroutineScope.launch(LogCorrelation.contextElement(traceId)) {
                    runCatching {
                        dispatchForUpload(file, file.extractDocumentMetaData())
                    }.fold(
                        onSuccess = { outcome ->
                            logger.info {
                                "'$file' " + when (outcome) {
                                    UploadOutcome.Retry -> error("Retry must be handled within uploadRetrying, not returned as a terminal outcome")
                                    UploadOutcome.Uploaded -> "uploaded"
                                    is UploadOutcome.Rejected -> "rejected (HTTP ${outcome.code}); moved to error directory and response file written"
                                    is UploadOutcome.DeferredUntilRestart -> "deferred until restart due to configuration error (HTTP ${outcome.code})"
                                    UploadOutcome.FileBusy -> "not uploaded; file is busy"
                                }
                            }
                        },
                        onFailure = { t: Throwable ->
                            when (t) {
                                is CancellationException -> {
                                    logger.debug {
                                        "Upload task for '${file}' was canceled. The upload might still have finished, though. " +
                                                "If the upload was in a retry loop, then the corresponding '.upload' file was removed " +
                                                "and the original filename restored."
                                    }
                                    throw t
                                }

                                else -> logger.error { "failed to upload '${file}': ${t.message}" }
                            }
                        }
                    )

                    isNull(processingInProgressCache.remove(file.absolutePathString())).also { missing ->
                        if (missing) {
                            logger.warn {
                                "File '${file.absolutePathString()}' was not in the processing cache when we tried to remove it from the cache! " +
                                        "It appears that we have a bug in our state management."
                            }
                        }
                    }
                }

                inProgressUploads[job] = TimeSource.Monotonic.markNow()

                job.invokeOnCompletion { _: Throwable? ->
                    inProgressUploads.remove(job)
                        .let { removed ->
                            if (removed == null) {
                                logger.warn {
                                    "Upload job for '${file.absolutePathString()}' was not in the in-progress jobs map when we tried to remove it! " +
                                            "It appears that we have a bug in our state management."
                                }
                            } else {
                                logger.info { "Upload for '${file.absolutePathString()}' took '${removed.elapsedNow().inWholeMilliseconds}' ms." }
                            }
                        }

                    // fingers crossed that all execution paths in the upload job release the permit
                    uploadGuard.release()
                }
            }
            .onCompletion { error: Throwable? ->
                when (error) {
                    !is CancellationException -> logger.error {
                        "Upload flow subscription terminated${if (error != null) " with error: '${error::class}'; message: '${error.message}'" else "."}"
                    }

                    else -> logger.debug { "Upload flow subscription terminated." }
                }
            }
            .collect()
    }

    private suspend fun dispatchForUpload(file: Path, docMetaData: DocumentMetaData): UploadOutcome =
        config.customer.getConnectorBySourceFolder(file, docMetaData).let { connector ->
            if (!file.isBusy()) {
                // limit parallelism of uploads; cdrUploadsDispatcher is defined as a limited parallelism IO dispatcher
                withContext(cdrUploadsDispatcher) {
                    retryUploadFileHandling.uploadRetrying(file, docMetaData, connector)
                }
            } else {
                logger.warn { "'$file' is still busy after '${config.fileBusyTestTimeout}'; giving up; file will be picked up again on next poll" }
                UploadOutcome.FileBusy
            }
        }

    private suspend fun Path.isBusy(): Boolean =
        runCatching {
            withTimeout(config.fileBusyTestTimeout.toMillis().milliseconds) {
                while (fileBusyTester.isBusy(this@isBusy)) {
                    logger.debug { "'${this@isBusy}' is still busy; waiting '${config.fileBusyTestInterval}' for it to become available" }
                    delay(config.fileBusyTestInterval)
                }
                false
            }
        }.fold(
            onSuccess = { it },
            onFailure = { t: Throwable ->
                when (t) {
                    is TimeoutCancellationException -> true // file is still busy
                    is CancellationException -> throw t
                    else -> {
                        logger.error { "Error while checking whether '${this@isBusy}' is still busy: '${t.message}'" }
                        throw t
                    }
                }
            }
        )

    companion object {
        const val EXTENSION_XML = "xml"

        const val DEFAULT_INITIAL_DELAY_MILLIS = 2_000L
        const val DEFAULT_RESTART_DELAY_MILLIS = 15_000L
        const val DEFAULT_RESTART_DELAY_SECONDS = DEFAULT_RESTART_DELAY_MILLIS / 1_000L
    }

}
