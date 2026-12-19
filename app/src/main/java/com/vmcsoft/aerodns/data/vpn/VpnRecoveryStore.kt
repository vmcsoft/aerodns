package com.vmcsoft.aerodns.data.vpn

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import com.vmcsoft.aerodns.domain.model.DnsConnectionConfig
import com.vmcsoft.aerodns.domain.model.DnsProtocol
import java.util.UUID

/** Active connection recovery and the Stop generation, separate from the next selected profile. */
internal class VpnRecoveryStore(private val preferences: SharedPreferences) {
    constructor(context: Context) : this(context.getSharedPreferences("vpn_recovery", Context.MODE_PRIVATE))

    companion object {
        const val STOP_GENERATION_KEY = "stopGeneration"
        private const val INITIAL_GENERATION = "initial"
    }

    fun startGeneration(): String = savedGeneration() ?: INITIAL_GENERATION

    private fun savedGeneration(): String? = preferences.getString(STOP_GENERATION_KEY, null)

    fun hasRecord(): Boolean = preferences.all.keys.any { it != STOP_GENERATION_KEY }

    fun load(): DnsConnectionConfig? = try {
        if (preferences.getInt("schema", 0) != 1) null else DnsConnectionConfig(
            serverId = requireNotNull(preferences.getString("serverId", null)),
            displayName = requireNotNull(preferences.getString("displayName", null)),
            protocol = DnsProtocol.valueOf(requireNotNull(preferences.getString("protocol", null))),
            upstreamAddresses = preferences.getString("addresses", "").orEmpty().split('\n').filter { it.isNotEmpty() },
            dohUrl = preferences.getString("dohUrl", null),
            customBootstrapIp = preferences.getString("bootstrapIp", null),
            allowUntrustedCertificates = preferences.getBoolean("untrustedCertificates", false),
            dotHostname = preferences.getString("dotHostname", null),
            connectionRequestId = preferences.getString("requestId", "").orEmpty(),
            enableExperimentalPacketLoop = preferences.getBoolean("packetLoop", false)
        ).also(::validateRecoveryConfig)
    } catch (_: IllegalArgumentException) {
        null
    } catch (_: ClassCastException) {
        null
    }

    // These tiny, infrequent records are committed after foreground promotion. A successful
    // return means restart/disconnect intent is durable before changing the live interface.
    @SuppressLint("UseKtx") // KTX edit discards the commit result needed to detect persistence failure.
    fun save(config: DnsConnectionConfig): Boolean {
        validateRecoveryConfig(config)
        return replaceRecord(savedGeneration())
            .putInt("schema", 1)
            .putString("serverId", config.serverId)
            .putString("displayName", config.displayName)
            .putString("protocol", config.protocol.name)
            .putString("addresses", config.upstreamAddresses.joinToString("\n"))
            .putString("dohUrl", config.dohUrl)
            .putString("bootstrapIp", config.customBootstrapIp)
            .putBoolean("untrustedCertificates", config.allowUntrustedCertificates)
            .putString("dotHostname", config.dotHostname)
            .putString("requestId", config.connectionRequestId)
            .putBoolean("packetLoop", config.enableExperimentalPacketLoop)
            .commit()
    }

    @SuppressLint("UseKtx") // Keep the persistence result visible to the service.
    fun clear(invalidateQueuedStarts: Boolean = false): Boolean {
        // A Stop must retire its active recovery record and older queued starts in the same commit.
        val generation = if (invalidateQueuedStarts) UUID.randomUUID().toString() else savedGeneration()
        if (replaceRecord(generation).commit()) return true
        // The first write can empty the in-memory map even if the disk write fails.
        // Store the equivalent initial generation if needed so an empty retry still writes to disk.
        return replaceRecord(generation ?: INITIAL_GENERATION).commit()
    }

    private fun replaceRecord(generation: String?): SharedPreferences.Editor = preferences.edit().clear().apply {
        if (generation != null) putString(STOP_GENERATION_KEY, generation)
    }
}

internal fun validateRecoveryConfig(config: DnsConnectionConfig) {
    require(config.serverId.isNotBlank() && config.displayName.isNotBlank()) { "Missing DNS profile identity" }
    require(config.upstreamAddresses.none { it.isBlank() || '\n' in it }) { "Invalid DNS addresses" }
    when (config.protocol) {
        DnsProtocol.STANDARD -> require(config.upstreamAddresses.isNotEmpty()) { "Missing DNS addresses" }
        DnsProtocol.DOH -> {
            require(config.dohUrl?.startsWith("https://", ignoreCase = true) == true) { "Missing HTTPS endpoint" }
            require(config.enableExperimentalPacketLoop) { "DoH requires DNS forwarding" }
        }
        DnsProtocol.DOT -> {
            require(!config.dotHostname.isNullOrBlank() && config.upstreamAddresses.isNotEmpty()) { "Missing DoT endpoint" }
            require(config.enableExperimentalPacketLoop) { "DoT requires DNS forwarding" }
        }
    }
}
