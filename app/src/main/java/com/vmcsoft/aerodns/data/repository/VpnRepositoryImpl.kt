package com.vmcsoft.aerodns.data.repository

import android.content.Context
import android.content.Intent
import android.net.VpnService
import android.os.Build
import android.util.Log
import com.vmcsoft.aerodns.data.local.DnsProviderData
import com.vmcsoft.aerodns.data.vpn.VpnRecoveryStore
import java.util.concurrent.atomic.AtomicLong
import com.vmcsoft.aerodns.data.vpn.DnsVpnService
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvent
import com.vmcsoft.aerodns.data.vpn.DnsVpnServiceEvents
import com.vmcsoft.aerodns.data.vpn.NetworkMonitor
import com.vmcsoft.aerodns.data.vpn.NetworkState
import com.vmcsoft.aerodns.domain.model.ConnectionState
import com.vmcsoft.aerodns.domain.model.DnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.DnsHealth
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import com.vmcsoft.aerodns.domain.model.DnsServer
import com.vmcsoft.aerodns.domain.model.NetworkIpStack
import com.vmcsoft.aerodns.domain.model.buildDnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.requiresPacketLoop
import com.vmcsoft.aerodns.domain.model.resolveSelectedProtocol
import com.vmcsoft.aerodns.domain.repository.NetworkCapabilitiesRepository
import com.vmcsoft.aerodns.domain.repository.SettingsRepository
import com.vmcsoft.aerodns.domain.repository.VpnRepository
import com.vmcsoft.aerodns.domain.repository.SpeedTestPause
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class VpnRepositoryImpl internal constructor(
    @ApplicationContext private val context: Context,
    private val networkMonitor: NetworkMonitor,
    private val networkCapabilitiesRepository: NetworkCapabilitiesRepository,
    private val settingsRepository: SettingsRepository,
    private val repositoryScope: CoroutineScope
) : VpnRepository {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        networkMonitor: NetworkMonitor,
        networkCapabilitiesRepository: NetworkCapabilitiesRepository,
        settingsRepository: SettingsRepository
    ) : this(context, networkMonitor, networkCapabilitiesRepository, settingsRepository,
        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate))

    private val _connectionState = MutableStateFlow<ConnectionState>(ConnectionState.Disconnected)
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val operationMutex = Mutex()
    private var lastConnectedServer: DnsServer? = null
    private var lastConnectedConfig: DnsConnectionConfig? = null
    /**
     * Full address plan of an adopted service-only restore, keyed to the [connectionRequestId]
     * that owns it. The display [DnsServer] only holds two slots per family; [addresses] keeps
     * every address known for the intent, in order, across handovers and speed-test resume.
     */
    private data class RestoredSnapshot(val connectionRequestId: String, val addresses: List<String>)
    private var restoredSnapshot: RestoredSnapshot? = null
    private var reconnectOperation: Long? = null
    private val userOperation = AtomicLong()
    private data class ConnectionRequest(val operation: Long, val connect: Boolean)
    private var pendingConnectionRequest: ConnectionRequest? = null
    private var lastExternalStop: DnsVpnServiceEvent.Stopped? = null
    private var selectionRevision = 0L
    private val restorationRevision = AtomicLong()
    private data class PausedConnection(
        val token: SpeedTestPause, val operation: Long, val revision: Long, val server: DnsServer,
        val config: DnsConnectionConfig, val knownAddresses: List<String>?,
        val stopped: DnsVpnServiceEvent.Stopped
    )
    private var pausedConnection: PausedConnection? = null

    companion object {
        private const val TAG = "VpnRepositoryImpl"
        private const val RECONNECT_DELAY_MS = 500L
        private const val CONNECT_TIMEOUT_MS = 5_000L
        private const val DISCONNECT_TIMEOUT_MS = 2_000L
    }

    init {
        // Monitor network changes and auto-reconnect
        repositoryScope.launch {
            networkMonitor.networkState
                // A refused callback registration or snapshot only ends automatic recovery.
                // It must not crash the restoring service or drop its adopted connection.
                // catch is upstream-only, so handler failures and cancellation still propagate.
                .catch { error ->
                    if (error is CancellationException || error !is RuntimeException) throw error
                    Log.e(TAG, "Network observation stopped", error)
                }
                .collect { networkState ->
                    handleNetworkChange(networkState)
                }
        }

        repositoryScope.launch {
            DnsVpnServiceEvents.events.collect { event ->
                handleServiceEvent(event)
            }
        }
    }

    private fun handleServiceEvent(event: DnsVpnServiceEvent) {
        pausedConnection?.let { pause ->
            // A later service action (including a system/notification stop) supersedes
            // the pause. The pause's own delayed stop delivery is harmless.
            if (event !== pause.stopped) {
                invalidateSpeedTestRestoration()
                pausedConnection = null
            }
        }
        when (event) {
            is DnsVpnServiceEvent.Established -> {
                // The command waiter and collector may both receive this event. Do not
                // revive it after the service has already emitted a newer terminal state.
                if (DnsVpnServiceEvents.events.replayCache.lastOrNull() !== event) return
                if (_connectionState.value is ConnectionState.Disconnecting) return
                val config = event.config
                val pending = lastConnectedConfig
                if (_connectionState.value is ConnectionState.Connecting && pending != null &&
                    pending.connectionRequestId != config.connectionRequestId) return
                val current = _connectionState.value as? ConnectionState.Connected
                // A completed probe belongs only to its established interface. A fresh
                // repository may adopt the latest service snapshot after restoration.
                if (current != null && current.activeConfig != config && event.health != DnsHealth.Checking) return
                if (current?.activeConfig == config && current.dnsHealth == event.health && current.controlPolicy == event.controlPolicy) return
                // Reuse the active profile only for the same established config; any independently
                // emitted request is adopted from its own config, even when the server ID matches.
                val server = lastConnectedServer?.takeIf { lastConnectedConfig == config }
                    ?: DnsProviderData.providers.firstOrNull {
                        it.id == config.serverId && it.isCanonicalFor(config)
                    }?.also { restoredSnapshot = null }
                    ?: adoptRestored(config, config.upstreamAddresses)
                lastConnectedServer = server
                lastConnectedConfig = config
                _connectionState.value = ConnectionState.Connected(
                    server,
                    current?.takeIf { it.activeConfig == config }?.connectedAtMillis ?: System.currentTimeMillis(),
                    currentPingMs = (event.health as? DnsHealth.Healthy)?.latencyMs,
                    activeConfig = config, dnsHealth = event.health, controlPolicy = event.controlPolicy
                )
            }
            is DnsVpnServiceEvent.Failed -> {
                if (event.config?.connectionRequestId == lastConnectedConfig?.connectionRequestId ||
                    (event.config == null && _connectionState.value is ConnectionState.Connecting)) {
                    lastConnectedServer = null
                    lastConnectedConfig = null
                    restoredSnapshot = null
                    _connectionState.value = ConnectionState.Error(event.message)
                }
            }
            is DnsVpnServiceEvent.Stopped -> {
                val currentConfig = lastConnectedConfig
                if (
                    currentConfig == null || (event.externalStop && event.config == null) ||
                    event.config?.connectionRequestId == currentConfig.connectionRequestId
                ) {
                    if (event.externalStop && lastExternalStop !== event) {
                        lastExternalStop = event
                        userOperation.incrementAndGet()
                        pendingConnectionRequest = null
                    }
                    if (_connectionState.value is ConnectionState.Error && event.persistenceError == null) return
                    if (reconnectOperation == null || event.externalStop) {
                        lastConnectedServer = null
                        restoredSnapshot = null
                    }
                    lastConnectedConfig = null
                    _connectionState.value = event.persistenceError?.let { ConnectionState.Error(it) }
                        ?: ConnectionState.Disconnected
                }
            }
        }
    }

    private suspend fun handleNetworkChange(networkState: NetworkState) {
        when (networkState) {
            is NetworkState.Available -> {
                // Networks present when observation began (including one started by a
                // restored service) are the baseline the interface was built on.
                if (networkState.initial) return
                // Validated physical-network membership changed; preserve the active profile.
                val currentState = _connectionState.value
                if (currentState is ConnectionState.Connected && reconnectOperation == null) {
                    Log.d(TAG, "Network changed, reconnecting VPN...")
                    reconnectVpn()
                }
            }
            is NetworkState.Lost -> {
                Log.d(TAG, "Network lost, VPN will reconnect when network is restored")
                // Don't disconnect, let VPN handle it gracefully
            }
        }
    }

    private suspend fun reconnectVpn() {
        val operation = userOperation.get()
        operationMutex.withLock {
            val server = lastConnectedServer ?: return
            val activeConfig = lastConnectedConfig ?: return
            if (_connectionState.value !is ConnectionState.Connected || operation != userOperation.get()) return
            if (reconnectOperation != null) {
                Log.d(TAG, "Already reconnecting, skipping")
                return
            }

            reconnectOperation = operation

            try {
                // Brief delay to allow network to stabilize
                delay(RECONNECT_DELAY_MS)

                // A newer user action or external service stop supersedes this reconnect.
                if (operation != userOperation.get() || lastConnectedConfig != activeConfig) return
                // Check if network is actually available
                if (!networkMonitor.isNetworkAvailable()) {
                    Log.d(TAG, "Network not available, skipping reconnect")
                    return
                }
                // An adopted restore reconnects from its complete address list, never through the
                // two-slot display profile. The plan is only committed when the restart dispatches.
                val snapshot = restoredSnapshot?.takeIf { it.connectionRequestId == activeConfig.connectionRequestId }
                val knownAddresses = snapshot?.let { knownAddressesFor(it.addresses, activeConfig) }
                // The profile read can suspend while Stop or a newer choice arrives. Never stop
                // a connection whose recovery record has already been retired or replaced.
                if (operation != userOperation.get() || lastConnectedConfig != activeConfig ||
                    !isRecoveryRecord(activeConfig)) return

                // Disconnect and reconnect
                Log.d(TAG, "Reconnecting to ${server.name}...")
                val systemManaged = (_connectionState.value as? ConnectionState.Connected)?.controlPolicy?.systemManaged == true
                if (!systemManaged) {
                    if (!disconnectInternal(clearLastServer = false)) return
                    delay(RECONNECT_DELAY_MS)
                }
                val expectedConfig = if (systemManaged) activeConfig else null
                if (operation != userOperation.get() || lastConnectedConfig != expectedConfig ||
                    !isRecoveryRecord(activeConfig)) return
                connectInternal(server, activeConfig, knownAddresses = knownAddresses,
                    isCurrent = {
                        operation == userOperation.get() &&
                            lastConnectedConfig == expectedConfig &&
                            isRecoveryRecord(activeConfig)
                    })

            } catch (e: Exception) {
                Log.e(TAG, "Error during reconnect", e)
                _connectionState.value = ConnectionState.Error("Reconnection failed: ${e.message}")
            } finally {
                reconnectOperation = null
            }
        }
    }

    private fun isRecoveryRecord(config: DnsConnectionConfig): Boolean =
        VpnRecoveryStore(context).load()?.connectionRequestId == config.connectionRequestId

    /**
     * A restored record only holds the addresses chosen for the network it started on.
     * When every family known for the restore (not just those the running config uses)
     * still matches the saved profile exactly, in order, append only the family it lacks.
     * Known addresses, their order, protocol, endpoint and TLS choice always come from the
     * restore. A profile that is missing, unreadable or edited since then (reordered,
     * replaced or added addresses) adds nothing.
     */
    private suspend fun knownAddressesFor(known: List<String>, active: DnsConnectionConfig): List<String> {
        if (known.isEmpty()) return known
        val knownIpv4 = known.filterNot { ':' in it }
        val knownIpv6 = known.filter { ':' in it }
        if (knownIpv4.isNotEmpty() && knownIpv6.isNotEmpty()) return known
        val stored = try {
            settingsRepository.getStoredResolver(active.serverId)
        } catch (error: IOException) {
            Log.e(TAG, "Could not read the saved resolver; reconnecting with the active snapshot", error)
            null
        } ?: return known
        val storedIpv4 = listOfNotNull(stored.primary.takeIf { it.isNotBlank() }, stored.secondary)
        val storedIpv6 = listOfNotNull(stored.ipv6Primary, stored.ipv6Secondary)
        val represented = listOf(knownIpv4 to storedIpv4, knownIpv6 to storedIpv6).filter { it.first.isNotEmpty() }
        val unchanged = stored.isCustom && represented.isNotEmpty() &&
            represented.all { (actual, saved) -> actual == saved } &&
            when (active.protocol) {
                DnsProtocol.STANDARD -> true
                DnsProtocol.DOH -> stored.dohUrl == active.dohUrl &&
                    stored.customBootstrapIp?.takeIf { it.isNotBlank() } == active.customBootstrapIp?.takeIf { it.isNotBlank() } &&
                    stored.allowUntrustedCertificates == active.allowUntrustedCertificates
                DnsProtocol.DOT -> stored.dotHostname == active.dotHostname
            }
        if (!unchanged) return known
        return known + if (knownIpv4.isEmpty()) storedIpv4 else storedIpv6
    }

    /** Adopts a service-only restore: a display profile plus its request-keyed address plan. */
    private fun adoptRestored(config: DnsConnectionConfig, addresses: List<String>): DnsServer =
        config.copy(upstreamAddresses = addresses).toRestoredServer().also {
            restoredSnapshot = RestoredSnapshot(config.connectionRequestId, addresses)
        }

    override suspend fun connect(server: DnsServer) {
        requestConnection { server to null }
    }

    override suspend fun connectSelected(fallback: DnsServer?): Boolean = requestConnection {
        settingsRepository.getSelectedResolver() ?: fallback?.let { it to null }
    }

    private suspend fun requestConnection(resolve: suspend () -> Pair<DnsServer, DnsProtocol?>?): Boolean {
        // Serialize state mutations with service events, while keeping the caller's cancellation.
        return withContext(repositoryScope.coroutineContext.minusKey(Job)) {
            runConnectionRequest(connect = true) { isCurrent ->
                if (!isCurrent()) return@runConnectionRequest true
                val selection = try {
                    resolve()
                } catch (error: IOException) {
                    Log.e(TAG, "Could not read the selected resolver", error)
                    if (isCurrent() && _connectionState.value !is ConnectionState.Connected) {
                        _connectionState.value = ConnectionState.Error("Could not read the selected resolver")
                    }
                    return@runConnectionRequest true
                }
                if (!isCurrent()) return@runConnectionRequest true
                val (server, protocol) = selection ?: return@runConnectionRequest false
                connectInternal(server, protocolOverride = protocol, isCurrent = isCurrent)
                true
            }
        }
    }

    override fun selectResolver(server: DnsServer, protocol: DnsProtocol, startIfDisconnected: Boolean) {
        invalidateSpeedTestRestoration()
        repositoryScope.launch {
            selectionRevision++
            // Automatic reconnect can briefly report Disconnected while it owns the stop/start.
            // A pending explicit Stop takes precedence over that transition.
            val vpnRequested = pendingConnectionRequest?.connect ?: when (_connectionState.value) {
                is ConnectionState.Connected, ConnectionState.Connecting -> true
                ConnectionState.Disconnecting, ConnectionState.Disconnected -> reconnectOperation == userOperation.get()
                is ConnectionState.Error -> false
            }
            if (startIfDisconnected || vpnRequested) {
                runConnectionRequest(connect = true) { isCurrent ->
                    if (commitSelection(server, protocol, isCurrent) && isCurrent()) {
                        connectInternal(server, protocolOverride = protocol, isCurrent = isCurrent)
                    }
                }
            } else {
                operationMutex.withLock { saveResolverSelection(server, protocol) }
            }
        }
    }

    override suspend fun saveResolverForConnection(
        protocol: DnsProtocol,
        save: suspend () -> DnsServer?,
        onSelectionSaved: (DnsServer, DnsProtocol) -> Unit
    ): (() -> Unit)? {
        invalidateSpeedTestRestoration()
        // Finish the committed save even if the screen goes away. Never hold the
        // operation lock across Android's permission dialog.
        return repositoryScope.async {
            val selection = ++selectionRevision
            runConnectionRequest<(() -> Unit)?>(connect = true) { isCurrent ->
                val server = save()
                if (selection != selectionRevision) return@runConnectionRequest null
                if (server == null) {
                    if (isCurrent() && _connectionState.value is ConnectionState.Connecting) {
                        _connectionState.value = ConnectionState.Disconnected
                    }
                    return@runConnectionRequest null
                }
                val resolved = server.resolveSelectedProtocol(protocol)
                if (!commitSelection(server, resolved, isCurrent) || selection != selectionRevision) {
                    return@runConnectionRequest null
                }
                // Stop cancels activation, but the selection is still the one we saved.
                onSelectionSaved(server, resolved)
                if (!isCurrent()) return@runConnectionRequest null
                // An already authorized connection belongs to the committed request,
                // not the lifetime of the screen that submitted the editor.
                if (isVpnPrepared()) {
                    connectInternal(server, protocolOverride = resolved, isCurrent = isCurrent)
                    return@runConnectionRequest null
                }
                val activate: () -> Unit = {
                    repositoryScope.launch {
                        // Starting a connection advances the operation, consuming this action.
                        if (isCurrent() && selection == selectionRevision) {
                            requestConnection { server to resolved }
                        }
                    }
                }
                activate
            }
        }.await()
    }

    private suspend fun saveResolverSelection(server: DnsServer, protocol: DnsProtocol): Boolean = try {
        settingsRepository.setSelectedResolver(server.id, protocol)
        true
    } catch (failure: IOException) {
        Log.e(TAG, "Could not save resolver selection", failure)
        false
    }

    private suspend fun commitSelection(
        server: DnsServer, protocol: DnsProtocol, isCurrent: () -> Boolean
    ): Boolean {
        if (saveResolverSelection(server, protocol)) return true
        if (isCurrent() && _connectionState.value !is ConnectionState.Connected) {
            _connectionState.value = ConnectionState.Error("Could not save resolver selection")
        }
        return false
    }

    private suspend fun <T> runConnectionRequest(
        connect: Boolean, execute: suspend (isCurrent: () -> Boolean) -> T
    ): T {
        val request = ConnectionRequest(userOperation.incrementAndGet(), connect)
        pendingConnectionRequest = request
        return try {
            operationMutex.withLock { execute { request.operation == userOperation.get() } }
        } finally {
            if (pendingConnectionRequest === request) pendingConnectionRequest = null
        }
    }

    private suspend fun connectInternal(
        server: DnsServer, restoredConfig: DnsConnectionConfig? = null,
        restoreExactConfig: Boolean = false, protocolOverride: DnsProtocol? = null,
        knownAddresses: List<String>? = null, isCurrent: () -> Boolean = { true }
    ) {
        if ((_connectionState.value as? ConnectionState.Connected)?.controlPolicy?.systemManaged == false) {
            if (!disconnectInternal(clearLastServer = true) &&
                (_connectionState.value as? ConnectionState.Connected)?.controlPolicy?.systemManaged != true) return
        }

        if (!isCurrent()) return
        val retainedConnection = _connectionState.value as? ConnectionState.Connected
        _connectionState.value = ConnectionState.Connecting

        try {
            val dnsConfig = when {
                restoredConfig != null && restoreExactConfig ->
                    restoredConfig.copy(connectionRequestId = buildConnectionRequestId(server))
                restoredConfig != null && knownAddresses != null ->
                    // Every known address, chosen and ordered for this network as a profile would be.
                    restoredConfig.copy(
                        upstreamAddresses = knownAddresses.orderedFor(networkCapabilitiesRepository.getActiveNetworkIpStack()),
                        connectionRequestId = buildConnectionRequestId(server)
                    )
                restoredConfig != null -> {
                    val upstreamAddresses = if (restoredConfig.upstreamAddresses.isEmpty()) {
                        emptyList()
                    } else {
                        val stack = networkCapabilitiesRepository.getActiveNetworkIpStack()
                        buildDnsConnectionConfig(server, stack, restoredConfig.protocol).getOrElse { error ->
                            Log.e(TAG, "Invalid DNS config for ${server.name} on network $stack", error)
                            _connectionState.value = retainedConnection ?: ConnectionState.Error(
                                error.message ?: "No compatible DNS addresses for current network"
                            )
                            return
                        }.upstreamAddresses
                    }
                    restoredConfig.copy(
                        upstreamAddresses = upstreamAddresses,
                        connectionRequestId = buildConnectionRequestId(server)
                    )
                }
                else -> {
                    val stack = networkCapabilitiesRepository.getActiveNetworkIpStack()
                    val selectedProtocol = server.resolveSelectedProtocol(
                        protocolOverride ?: settingsRepository.getSelectedDnsProtocol()
                    )
                    val enablePacketLoop = settingsRepository.isExperimentalPacketLoopEnabled() ||
                        selectedProtocol.requiresPacketLoop()
                    buildDnsConnectionConfig(server, stack, selectedProtocol).getOrElse { error ->
                        Log.e(TAG, "Invalid DNS config for ${server.name} on network $stack", error)
                        _connectionState.value = retainedConnection ?: ConnectionState.Error(
                            error.message ?: "No compatible DNS addresses for current network"
                        )
                        return
                    }.copy(
                        connectionRequestId = buildConnectionRequestId(server),
                        enableExperimentalPacketLoop = enablePacketLoop
                    )
                }
            }
            // Preferences/network reads can suspend while a newer choice is made.
            if (!isCurrent()) {
                if (_connectionState.value is ConnectionState.Connecting) {
                    _connectionState.value = retainedConnection ?: ConnectionState.Disconnected
                }
                return
            }
            lastConnectedConfig = dnsConfig
            lastConnectedServer = when {
                // Handover and exact speed-test resume carry the snapshot plan to the new request.
                restoredConfig != null && knownAddresses != null -> if (restoreExactConfig) {
                    server.also { restoredSnapshot = RestoredSnapshot(dnsConfig.connectionRequestId, knownAddresses) }
                } else {
                    adoptRestored(dnsConfig, knownAddresses)
                }
                // Any non-snapshot connection supersedes stale snapshot state.
                else -> server.also { restoredSnapshot = null }
            }

            val intent = DnsVpnService.connectionIntent(context, dnsConfig)
            val previousEvent = DnsVpnServiceEvents.events.replayCache.lastOrNull()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }

            when (val event = awaitConnectResult(dnsConfig, previousEvent)) {
                is DnsVpnServiceEvent.Established -> {
                    handleServiceEvent(event)

                    Log.d(TAG, "Connected to ${server.name}")
                }
                is DnsVpnServiceEvent.Failed -> {
                    lastConnectedConfig = null
                    restoredSnapshot = null
                    _connectionState.value = ConnectionState.Error(event.message)
                }
                is DnsVpnServiceEvent.Stopped -> handleServiceEvent(event)
                else -> {
                    lastConnectedConfig = null
                    restoredSnapshot = null
                    // Cancel only this timed-out attempt, never a newer service connection.
                    context.startService(Intent(context, DnsVpnService::class.java).apply {
                        action = DnsVpnService.ACTION_DISCONNECT
                        putExtra(DnsVpnService.EXTRA_DISCONNECT_REQUEST_ID, dnsConfig.connectionRequestId)
                    })
                    _connectionState.value = ConnectionState.Error("VPN connection timed out")
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to connect", e)
            lastConnectedConfig = null
            restoredSnapshot = null
            _connectionState.value = ConnectionState.Error(e.message ?: "Failed to connect")
        }
    }

    override suspend fun disconnect() {
        if ((_connectionState.value as? ConnectionState.Connected)?.controlPolicy?.systemManaged == true) return
        // Serialize state mutations with service events, while keeping the caller's cancellation.
        withContext(repositoryScope.coroutineContext.minusKey(Job)) {
            runConnectionRequest(connect = false) { isCurrent ->
                if (isCurrent()) disconnectInternal(clearLastServer = true)
            }
        }
    }

    private suspend fun disconnectInternal(clearLastServer: Boolean): Boolean {
        val previousState = _connectionState.value
        val configToStop = lastConnectedConfig
        _connectionState.value = ConnectionState.Disconnecting

        try {
            val intent = Intent(context, DnsVpnService::class.java).apply {
                action = DnsVpnService.ACTION_DISCONNECT
                putExtra(DnsVpnService.EXTRA_PRESERVE_RECOVERY, !clearLastServer)
            }
            val previousEvent = DnsVpnServiceEvents.events.replayCache.lastOrNull()
            context.startService(intent)

            val stopped = awaitDisconnectResult(configToStop, previousEvent)
            if (stopped == null) {
                _connectionState.value = previousState
                DnsVpnServiceEvents.events.replayCache.lastOrNull()?.let(::handleServiceEvent)
                return false
            }
            if (clearLastServer) {
                lastConnectedServer = null
                restoredSnapshot = null
            }
            lastConnectedConfig = null
            _connectionState.value = stopped.persistenceError?.let { ConnectionState.Error(it) }
                ?: ConnectionState.Disconnected
            if (stopped.persistenceError != null) return false

            Log.d(TAG, "Disconnected")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to disconnect", e)
            _connectionState.value = ConnectionState.Error(e.message ?: "Failed to disconnect")
            return false
        }
    }

    override fun invalidateSpeedTestRestoration() {
        restorationRevision.incrementAndGet()
    }

    override suspend fun pauseForSpeedTest(): SpeedTestPause? {
        // Wait for an in-flight connect rather than superseding it. A newer user
        // request while we wait still invalidates this pause and its restoration.
        val operation = userOperation.get()
        val revision = restorationRevision.get()
        return withContext(repositoryScope.coroutineContext.minusKey(Job)) {
            operationMutex.withLock {
                if (operation != userOperation.get() || revision != restorationRevision.get()) return@withLock null
                val connected = _connectionState.value as? ConnectionState.Connected ?: return@withLock null
                check(!connected.controlPolicy.systemManaged) { "Check Android VPN settings and turn off Always-on VPN before running a speed test." }
                val config = connected.activeConfig ?: return@withLock null
                val knownAddresses = restoredSnapshot?.takeIf { it.connectionRequestId == config.connectionRequestId }?.addresses
                check(disconnectInternal(clearLastServer = true)) { "VPN did not stop for the speed test" }
                val stopped = DnsVpnServiceEvents.events.replayCache.lastOrNull() as? DnsVpnServiceEvent.Stopped
                if (operation != userOperation.get() || revision != restorationRevision.get()) return@withLock null
                check(_connectionState.value == ConnectionState.Disconnected && stopped?.config == config) {
                    "VPN did not stop for the speed test"
                }
                SpeedTestPause().also { token ->
                    pausedConnection = PausedConnection(
                        token, operation, revision, connected.server, config, knownAddresses, requireNotNull(stopped)
                    )
                }
            }
        }
    }

    override suspend fun restoreAfterSpeedTest(pause: SpeedTestPause) {
        withContext(repositoryScope.coroutineContext.minusKey(Job)) {
            operationMutex.withLock {
                val saved = pausedConnection?.takeIf { it.token === pause } ?: return@withLock
                pausedConnection = null // Consume once, including invalidated/failed attempts.
                if (saved.operation != userOperation.get() || saved.revision != restorationRevision.get() ||
                    _connectionState.value != ConnectionState.Disconnected ||
                    DnsVpnServiceEvents.events.replayCache.lastOrNull() !== saved.stopped) return@withLock
                connectInternal(saved.server, saved.config, restoreExactConfig = true,
                    knownAddresses = saved.knownAddresses,
                    isCurrent = { saved.operation == userOperation.get() && saved.revision == restorationRevision.get() })
            }
        }
    }

    override fun isVpnPrepared(): Boolean {
        return VpnService.prepare(context) == null
    }

    private suspend fun awaitConnectResult(
        config: DnsConnectionConfig,
        previousEvent: DnsVpnServiceEvent?
    ): DnsVpnServiceEvent? {
        return withTimeoutOrNull(CONNECT_TIMEOUT_MS) {
            DnsVpnServiceEvents.events.first { event ->
                if (event === previousEvent) return@first false
                when (event) {
                    is DnsVpnServiceEvent.Established ->
                        event.config.connectionRequestId == config.connectionRequestId
                    is DnsVpnServiceEvent.Failed ->
                        event.config == null || event.config.connectionRequestId == config.connectionRequestId
                    is DnsVpnServiceEvent.Stopped -> event.externalStop &&
                        (event.config == null || event.config.connectionRequestId == config.connectionRequestId)
                }
            }
        }
    }

    private suspend fun awaitDisconnectResult(
        config: DnsConnectionConfig?, previous: DnsVpnServiceEvent?
    ): DnsVpnServiceEvent.Stopped? {
        return withTimeoutOrNull(DISCONNECT_TIMEOUT_MS) {
            DnsVpnServiceEvents.events.filterIsInstance<DnsVpnServiceEvent.Stopped>().first { event ->
                event !== previous &&
                    (config == null || event.config?.connectionRequestId == config.connectionRequestId)
            }
        }
    }

    private fun buildConnectionRequestId(server: DnsServer): String {
        return "${server.id}-${System.currentTimeMillis()}-${System.nanoTime()}"
    }
}

/** getOrderedDnsAddresses for a complete list: same family preference and fallback, order kept. */
private fun List<String>.orderedFor(stack: NetworkIpStack): List<String> {
    val ipv4 = filterNot { ':' in it }
    val ipv6 = filter { ':' in it }
    return when (stack) {
        NetworkIpStack.IPv4_ONLY -> ipv4.ifEmpty { ipv6 }
        NetworkIpStack.IPv6_ONLY -> ipv6.ifEmpty { ipv4 }
        NetworkIpStack.DUAL_STACK -> ipv6 + ipv4
    }
}

/**
 * True when [config] carries at least one address, every address family present in [config] is
 * exactly this resolver's canonical list for that family in order, and its protocol, endpoint,
 * bootstrap IP and TLS policy match this built-in preset. A filtered single-family canonical
 * record still matches so the provider can supply the family it lacks; URL-only or customized
 * records are adopted as snapshots instead.
 */
private fun DnsServer.isCanonicalFor(config: DnsConnectionConfig): Boolean {
    if (config.upstreamAddresses.isEmpty() || config.protocol !in supportedProtocols) return false
    val ipv4 = config.upstreamAddresses.filterNot { ':' in it }
    val ipv6 = config.upstreamAddresses.filter { ':' in it }
    val canonicalAddresses =
        (ipv4.isEmpty() || ipv4 == listOfNotNull(primary.takeIf { it.isNotBlank() }, secondary)) &&
        (ipv6.isEmpty() || ipv6 == listOfNotNull(ipv6Primary, ipv6Secondary))
    val canonicalProtocol = when (config.protocol) {
        DnsProtocol.STANDARD -> true
        DnsProtocol.DOH -> dohUrl == config.dohUrl &&
            customBootstrapIp?.takeIf { it.isNotBlank() } == config.customBootstrapIp?.takeIf { it.isNotBlank() } &&
            allowUntrustedCertificates == config.allowUntrustedCertificates
        DnsProtocol.DOT -> dotHostname == config.dotHostname &&
            customBootstrapIp?.takeIf { it.isNotBlank() } == config.customBootstrapIp?.takeIf { it.isNotBlank() } &&
            allowUntrustedCertificates == config.allowUntrustedCertificates
    }
    return canonicalAddresses && canonicalProtocol
}

private fun DnsConnectionConfig.toRestoredServer(): DnsServer {
    val ipv4 = upstreamAddresses.filterNot { ':' in it }
    val ipv6 = upstreamAddresses.filter { ':' in it }
    return DnsServer(
        id = serverId, name = displayName, primary = ipv4.firstOrNull().orEmpty(),
        secondary = ipv4.getOrNull(1), ipv6Primary = ipv6.firstOrNull(), ipv6Secondary = ipv6.getOrNull(1),
        dohUrl = dohUrl, customBootstrapIp = customBootstrapIp,
        allowUntrustedCertificates = allowUntrustedCertificates, dotHostname = dotHostname,
        supportedProtocols = listOf(protocol), isCustom = true
    )
}
