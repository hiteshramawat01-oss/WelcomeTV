package com.guestexperience.tv.data

import com.guestexperience.shared.cloud.CloudError
import com.guestexperience.shared.cloud.CloudResult
import com.guestexperience.shared.cloud.TvCloudClient
import com.guestexperience.shared.cloud.TvSyncReply
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.time.OffsetDateTime

sealed interface CloudStatus {
    /** This build has no Supabase URL/key. */
    data object NotConfigured : CloudStatus

    /** The host hasn't turned cloud on for this TV. */
    data object Off : CloudStatus

    data object Connecting : CloudStatus

    /** Registered; waiting for a host to enter [code] in the Host app. */
    data class WaitingForClaim(val code: String, val expiresAtMs: Long?) : CloudStatus

    data class Connected(val name: String, val lastSyncMs: Long) : CloudStatus

    data class Problem(val message: String) : CloudStatus
}

/**
 * Keeps this TV in step with its cloud copy while the guest screen or the screensaver is showing.
 *
 *  - Once a minute it asks the cloud for anything newer than the version it has, and applies it.
 *  - When content changes on the TV itself (remote control, or a phone on the same Wi-Fi), it uploads
 *    it. If the host saved in the meantime, the host's version wins.
 *  - Nothing is lost offline: the TV keeps showing its last content and retries later.
 */
class CloudSync(
    private val repository: TvRepository,
    private val client: TvCloudClient,
    private val appVersion: String,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _status = MutableStateFlow<CloudStatus>(if (client.isConfigured) CloudStatus.Off else CloudStatus.NotConfigured)
    val status: StateFlow<CloudStatus> = _status.asStateFlow()

    private val lock = Mutex()
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var users = 0
    private var jobs: List<Job> = emptyList()

    /** Polls every few seconds instead of every minute while the TV shows its claim code. */
    @Volatile var fastPoll: Boolean = false
        set(value) {
            field = value
            if (value) syncNow()
        }

    /** Called by each screen that shows content (activity, screensaver). Syncing runs while any is visible. */
    @Synchronized
    fun acquire() {
        users++
        if (users > 1) return
        jobs = listOf(
            scope.launch { loop() },
            scope.launch { repository.localChanges.collect { syncNow() } },
        )
    }

    @Synchronized
    fun release() {
        users = (users - 1).coerceAtLeast(0)
        if (users == 0) {
            jobs.forEach { it.cancel() }
            jobs = emptyList()
        }
    }

    fun syncNow() {
        wake.trySend(Unit)
    }

    fun enable() {
        scope.launch {
            repository.setCloudEnabled(true)
            _status.value = CloudStatus.Connecting
            syncNow()
        }
    }

    /** Stops syncing on this TV and forgets its cloud record. The host can then remove it in the Host app. */
    fun disconnect() {
        scope.launch {
            lock.withLock {
                repository.setCloudEnabled(false)
                repository.clearCloudIdentity()
                _status.value = CloudStatus.Off
            }
        }
    }

    private suspend fun loop() {
        while (scope.isActive) {
            val next = try {
                lock.withLock { syncOnce() }
            } catch (e: Exception) {
                if (e is kotlinx.coroutines.CancellationException) throw e
                _status.value = CloudStatus.Problem("Something went wrong (${e.javaClass.simpleName}). Retrying.")
                SLOW_MS
            }
            withTimeoutOrNull(next) { wake.receive() }
        }
    }

    /** One round trip. Returns how long to wait before the next one. */
    private suspend fun syncOnce(): Long {
        if (!client.isConfigured) {
            _status.value = CloudStatus.NotConfigured
            return IDLE_MS
        }
        if (!repository.cloudEnabled.first()) {
            _status.value = CloudStatus.Off
            return IDLE_MS
        }

        val identity = repository.cloudIdentity() ?: return register()

        val reply = when (val r = client.sync(identity.tvId, identity.secret, identity.version, appVersion)) {
            is CloudResult.Failed -> return fail(r)
            is CloudResult.Ok -> r.value
        }
        return when {
            reply.isUnknown -> {
                // The cloud record is gone (for example the database was reset): start again.
                repository.clearCloudIdentity()
                RETRY_MS
            }
            !reply.isClaimed -> {
                _status.value = CloudStatus.WaitingForClaim(reply.claimCode.orEmpty(), parseTime(reply.claimExpiresAt))
                if (fastPoll) FAST_MS else NORMAL_MS
            }
            else -> claimed(identity, reply)
        }
    }

    private suspend fun register(): Long {
        _status.value = CloudStatus.Connecting
        val secret = TvCloudClient.newSecret()
        return when (val r = client.register(secret, appVersion)) {
            is CloudResult.Failed -> fail(r)
            is CloudResult.Ok -> {
                repository.saveCloudIdentity(r.value.tvId, secret)
                _status.value = CloudStatus.WaitingForClaim(r.value.claimCode, parseTime(r.value.claimExpiresAt))
                if (fastPoll) FAST_MS else NORMAL_MS
            }
        }
    }

    private suspend fun claimed(identity: CloudIdentity, reply: TvSyncReply): Long {
        // 1. Upload: the first time after a claim, or after an edit made on this TV.
        if (reply.needsSeed || identity.pendingPush) {
            val content = repository.currentContent()
            val base = if (reply.needsSeed) reply.version else identity.version
            when (val pushed = client.push(identity.tvId, identity.secret, content, base)) {
                is CloudResult.Ok -> {
                    repository.markPushed(pushed.value, content.updatedAt)
                    _status.value = CloudStatus.Connected(reply.name, clock())
                    return NORMAL_MS
                }
                is CloudResult.Failed -> when (pushed.error) {
                    // The host saved in the meantime: their version wins (applied below).
                    CloudError.CONFLICT -> repository.dropPendingPush()
                    else -> return fail(pushed)
                }
            }
        }

        // 2. Download: newer content from the host.
        val incoming = reply.content
        if (incoming != null && reply.version > identity.version) {
            val decoded = reply.decodedContent()
            val problem = if (decoded == null) "unreadable" else repository.applyCloudContent(decoded, reply.version)?.field
            if (problem != null) {
                if (decoded == null) repository.markPushed(reply.version, -1)
                _status.value = CloudStatus.Problem("This TV couldn't use the latest content from the Host app ($problem). Update both apps.")
                return NORMAL_MS
            }
        } else if (reply.version < identity.version) {
            // The cloud is behind this TV (e.g. after the host removed and re-added it): adopt its number.
            repository.markPushed(reply.version, -1)
        }
        _status.value = CloudStatus.Connected(reply.name, clock())
        return NORMAL_MS
    }

    private fun fail(r: CloudResult.Failed): Long {
        val keep = _status.value
        _status.value = when (r.error) {
            CloudError.OFFLINE -> CloudStatus.Problem("No internet connection. The TV keeps showing its current content and will try again.")
            CloudError.NOT_CONFIGURED -> CloudStatus.NotConfigured
            CloudError.RATE_LIMITED -> keep
            else -> CloudStatus.Problem("The cloud didn't respond as expected (${r.detail ?: r.error.name}). Retrying.")
        }
        return SLOW_MS
    }

    private fun parseTime(iso: String?): Long? =
        iso?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() }

    private companion object {
        const val FAST_MS = 5_000L
        const val RETRY_MS = 1_000L
        const val NORMAL_MS = 60_000L
        const val SLOW_MS = 120_000L
        const val IDLE_MS = 10 * 60_000L
    }
}
