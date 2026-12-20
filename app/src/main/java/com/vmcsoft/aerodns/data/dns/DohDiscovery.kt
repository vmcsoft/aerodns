package com.vmcsoft.aerodns.data.dns

import android.net.Network
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.io.IOException

internal class DiscoveryBusyException : IOException()

/** Android's network-scoped getAllByName can outlive the caller and ignore interruption. */
internal class DohDiscovery {
    private data class Key(val network: Network, val hostname: String)

    // Process lifetime, not a child of a packet worker: cancelling one waiter must
    // neither join the OS lookup nor cancel the answer for another waiter.
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val pending = mutableMapOf<Key, Deferred<DohEndpoint>>()

    suspend fun lookup(network: Network, hostname: String): DohEndpoint {
        val key = Key(network, hostname)
        currentCoroutineContext().ensureActive()
        val answer = admit(key) ?: run {
            // Allow short bursts (e.g. parallel Speed Test profiles) to drain.
            // No executor queue; the caller's existing deadline also bounds this wait.
            delay(50)
            admit(key) ?: throw DiscoveryBusyException()
        }
        return answer.await()
    }

    private fun admit(key: Key): Deferred<DohEndpoint>? = synchronized(pending) {
        pending[key]?.let { return it }
        if (pending.size >= MAX_LOOKUPS) return null
        val answer = scope.async { resolveOnNetwork(key.network, key.hostname) }
        pending[key] = answer
        answer.invokeOnCompletion {
            synchronized(pending) { pending.remove(key) }
        }
        answer
    }

    private companion object {
        const val MAX_LOOKUPS = 8
    }
}
