package io.github.realtvop.pixelcardemulator

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.nfc.NfcAdapter
import android.nfc.NfcManager
import android.nfc.cardemulation.CardEmulation
import android.os.Build
import androidx.annotation.StringRes
import java.lang.ref.WeakReference
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

private const val RawPreferences = "raw_nfc_state"
private const val RawRestorePendingKey = "restore_pending"
private const val RawSnapshotKey = "original_configuration"
private const val RawLastActiveUidKey = "last_active_uid"
private const val RawRoutingRestorePendingKey = "routing_restore_pending"
private const val RawRoutingSnapshotKey = "original_routing_table"
private const val RawOemRoutingOverrideKey = "oem_routing_override_active"
private const val ResponseTimeoutSeconds = 4L
private const val PollingPauseMillis = 40_000L

private const val CoreGroup = 0
private const val MessageTypeCommand = 1
private const val CoreSetConfig = 0x02
private const val CoreGetConfig = 0x03

internal const val NfccConfigControl = 0x85
internal const val LaBitFrameSdd = 0x30
internal const val LaPlatformConfig = 0x31
internal const val LaSelInfo = 0x32
internal const val LaNfcid1 = 0x33
internal const val LiARatsTb1 = 0x58
internal const val LiAHistoricalBytes = 0x59

private val SnapshotParameters = listOf(
    NfccConfigControl,
    LaBitFrameSdd,
    LaPlatformConfig,
    LaSelInfo,
    LaNfcid1,
    LiARatsTb1,
    LiAHistoricalBytes,
)
private val RequiredSnapshotParameters = SnapshotParameters - LiAHistoricalBytes

internal object RawNfcDeviceCatalog {
    private val manufacturer = Build.MANUFACTURER.lowercase()
    private val model = Build.MODEL.uppercase()

    val isAllowlisted: Boolean
        get() = manufacturer in setOf("google", "samsung", "oneplus") ||
            (manufacturer == "sony" && model == "XQ-EC72")

    val defaultParams: NfcAParams
        get() = when (manufacturer) {
            "google" -> NfcAParams.Pixel
            "samsung" -> NfcAParams.SamsungDhType4A
            else -> NfcAParams.CtsType4A
        }

    val prefersDiscoveryTechnology: Boolean
        get() = Build.VERSION.SDK_INT >= 35 && manufacturer == "oneplus" && model == "CPH2747"

    val prefersUidOnly: Boolean
        get() = manufacturer == "oneplus" && model == "CPH2747"

    val allowsDiscoveryTechnologyFallback: Boolean
        get() = when (manufacturer) {
            "samsung" -> Build.VERSION.SDK_INT >= 35
            "oneplus" -> Build.VERSION.SDK_INT >= 35
            "sony" -> model == "XQ-EC72" && Build.VERSION.SDK_INT >= 35
            else -> false
        }
}

internal class RawNciCardEmulator(
    private val context: Context,
    private val shouldRestartDiscovery: () -> Boolean = { true },
    private val shouldRouteToHost: () -> Boolean = { false },
) : NfcCardEmulationBackend {
    private val preferences = context.getSharedPreferences(RawPreferences, Context.MODE_PRIVATE)
    private val adapter = context.getSystemService(NfcManager::class.java)?.defaultAdapter
    private val transport = RawNciTransport(context, adapter)
    private val pollingControl = PollingControl(context, adapter)

    @Volatile
    var lastRoutingStatus: String? = null
        private set

    override val isSupported: Boolean
        get() = transport.isSupported

    val hasPendingRestore: Boolean
        get() = preferences.getBoolean(RawRestorePendingKey, false) ||
            hasPendingRoutingRestore ||
            hasPendingOemRoutingRestore

    private val hasPendingRoutingRestore: Boolean
        get() = preferences.getBoolean(RawRoutingRestorePendingKey, false)

    private val hasPendingOemRoutingRestore: Boolean
        get() = preferences.getBoolean(RawOemRoutingOverrideKey, false)

    fun setActivity(activity: Activity?) {
        pollingControl.setActivity(activity)
    }

    override fun activate(uid: ByteArray, config: CardEmulationConfig) {
        require(uid.size in SupportedUidSizes) { "Unsupported UID length" }
        ensureNfcEnabled()

        var oemRoutingApplied = false
        var oemRoutingError: String? = null
        if (shouldRouteToHost()) {
            val oemResult = tryOemOverwriteRoutingTable(
                protocol = CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DH,
                technology = CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DH,
                emptyAid = CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DH,
                sc = CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_UNSET,
            )
            if (oemResult.isSuccess) {
                preferences.edit().putBoolean(RawOemRoutingOverrideKey, true).commit()
                lastRoutingStatus = oemResult.getOrNull()
                oemRoutingApplied = true
            } else {
                oemRoutingError = oemResult.exceptionOrNull()?.message
            }
        } else if (hasPendingOemRoutingRestore) {
            restoreOemRouting()
        }

        val original = if (preferences.getBoolean(RawRestorePendingKey, false)) {
            loadSnapshot()
        } else {
            pollingControl.withPaused { readCompleteSnapshot() }.also(::savePendingSnapshot)
        }
        check(original.keys.containsAll(RequiredSnapshotParameters)) {
            context.getString(R.string.raw_snapshot_incomplete)
        }

        preferences.edit().putString(RawLastActiveUidKey, uid.toHex()).commit()

        pollingControl.withPaused(fieldResetDelayMillis()) {
            setPreferredConfiguration(uid, config)
            requireUid(uid, R.string.raw_uid_not_retained)
            if (!oemRoutingApplied) {
                applyHostRoutingIfRequested(oemRoutingError)
            }
        }

        if (!uidMatches(uid)) {
            pollingControl.withPaused(fieldResetDelayMillis()) {
                setPreferredConfiguration(uid, config)
                Thread.sleep(120)
                requireUid(uid, R.string.raw_uid_overwritten_after_resume)
                if (!oemRoutingApplied) {
                    applyHostRoutingIfRequested(oemRoutingError)
                }
            }
            requireUid(uid, R.string.raw_uid_overwritten_after_replay)
        }
    }

    /**
     * Read-only inspection of live NFC controller parameters via `CORE_GET_CONFIG`.
     * Does not pause polling or modify any controller or stored state.
     */
    fun readLiveConfig(): Pair<Map<Int, ByteArray>?, String?> {
        if (adapter == null) return null to context.getString(R.string.nfc_unavailable)
        if (!adapter.isEnabled) return null to context.getString(R.string.nfc_turn_on_to_activate)
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            return null to context.getString(R.string.permission_required)
        }
        if (!transport.isSupported) return null to context.getString(R.string.uid_emulation_unsupported)

        val values = linkedMapOf<Int, ByteArray>()
        var lastError: Throwable? = null
        runCatching { values.putAll(getConfig(SnapshotParameters)) }
            .onFailure { lastError = it }
        for (parameter in SnapshotParameters) {
            if (parameter !in values) {
                runCatching { values.putAll(getConfig(listOf(parameter))) }
                    .onFailure { lastError = it }
            }
        }
        return if (values.isNotEmpty()) {
            values to null
        } else {
            null to (lastError?.message ?: context.getString(R.string.raw_communication_failed))
        }
    }

    /**
     * Read-only inspection of the live listen-mode routing table via `RF_GET_LISTEN_MODE_ROUTING`.
     */
    fun readLiveRoutingTable(): Pair<List<NciRoutingEntry>?, String?> {
        if (adapter == null) return null to context.getString(R.string.nfc_unavailable)
        if (!adapter.isEnabled) return null to context.getString(R.string.nfc_turn_on_to_activate)
        if (context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) != PackageManager.PERMISSION_GRANTED) {
            return null to context.getString(R.string.permission_required)
        }
        if (!transport.isSupported) return null to context.getString(R.string.uid_emulation_unsupported)

        return runCatching {
            val (rsp, ntfs) = transport.commandWithNotifications(RfManagementGroup, RfGetListenModeRouting, ByteArray(0))
            val status = rsp.firstOrNull()?.toInt()?.and(0xFF)
            if (status != 0) {
                return null to "RF_GET_LISTEN_MODE_ROUTING RSP status 0x%02X".format(status ?: -1)
            }
            if (ntfs.isEmpty()) {
                return null to "RF_GET_LISTEN_MODE_ROUTING RSP OK, no NTF received"
            }
            val entries = ntfs.flatMap { parseRoutingNtfPayload(it).second }
            entries to null
        }.getOrElse { error ->
            null to (error.message ?: context.getString(R.string.raw_communication_failed))
        }
    }

    fun isOverrideRoutingApiAvailable(): Boolean {
        val nfcAdapter = adapter ?: return false
        val ceAvailable = runCatching {
            val ce = CardEmulation.getInstance(nfcAdapter)
            findMethod(
                ce.javaClass,
                "overrideRoutingTable",
                Activity::class.java,
                String::class.java,
                String::class.java,
            )
        }.isSuccess
        val oemAvailable = runCatching {
            val ext = findMethod(NfcAdapter::class.java, "getNfcOemExtension").invoke(nfcAdapter)
                ?: error("null")
            runCatching {
                findMethod(
                    ext.javaClass,
                    "overwriteRoutingTable",
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                )
            }.getOrElse {
                findMethod(
                    ext.javaClass,
                    "overwriteRoutingTable",
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                )
            }
        }.isSuccess
        return ceAvailable || oemAvailable
    }

    fun inspectOemRoutingDiagnostics(): String {
        val nfcAdapter = adapter ?: return "no NfcAdapter"
        return runCatching {
            val ext = findMethod(NfcAdapter::class.java, "getNfcOemExtension").invoke(nfcAdapter)
                ?: return "getNfcOemExtension() returned null"
            val methods = ext.javaClass.methods
                .filter {
                    val n = it.name.lowercase()
                    "rout" in n || "emulate" in n || "nfcee" in n
                }
                .map { "${it.name}(${it.parameterCount})" }
                .distinct()
                .sorted()
            val statusStr = runCatching {
                val statusObj = findMethod(ext.javaClass, "getRoutingStatus").invoke(ext)
                if (statusObj == null) {
                    "null"
                } else {
                    val cls = statusObj.javaClass
                    val def = runCatching { findMethod(cls, "getDefaultRoute").invoke(statusObj) }.getOrNull()
                    val iso = runCatching { findMethod(cls, "getDefaultIsoDepRoute").invoke(statusObj) }.getOrNull()
                    val off = runCatching { findMethod(cls, "getDefaultOffHostRoute").invoke(statusObj) }.getOrNull()
                    if (def != null || iso != null || off != null) {
                        "default=$def, isoDep=$iso, offHost=$off"
                    } else {
                        statusObj.toString()
                    }
                }
            }.getOrElse { "err:${it.cause?.message ?: it.message}" }
            val tableStr = runCatching {
                val tbl = findMethod(ext.javaClass, "getRoutingTable").invoke(ext)
                when (tbl) {
                    is Collection<*> -> "${tbl.size} entries"
                    null -> "null"
                    else -> tbl.toString()
                }
            }.getOrElse { "err:${it.cause?.message ?: it.message}" }
            "methods=[${methods.joinToString(", ")}]; status=[$statusStr]; table=[$tableStr]"
        }.getOrElse { error ->
            "unavailable (${error.cause?.message ?: error.message})"
        }
    }

    override fun deactivate() {
        ensureNfcEnabled()
        if (hasPendingOemRoutingRestore) {
            restoreOemRouting()
        }
        val wasRawRoutingPending = hasPendingRoutingRestore
        val lastActiveUid = preferences.getString(RawLastActiveUidKey, null)
            ?.let { runCatching { it.hexToBytes() }.getOrNull() }
        val snapshot = loadSnapshot().takeIf { preferences.getBoolean(RawRestorePendingKey, false) }
        pollingControl.withPaused {
            restoreRoutingIfNeeded()
            if (snapshot != null) {
                // Always clear LA_NFCID1 with empty bytes rather than writing back a potentially
                // stale card UID captured in an earlier snapshot.
                val restoreParams = snapshot.entries.map { (id, value) ->
                    if (id == LaNfcid1) id to ByteArray(0) else id to value
                }
                setConfig(restoreParams)
            } else {
                setConfig(
                    listOf(
                        NfccConfigControl to byteArrayOf(0x01),
                        LaNfcid1 to ByteArray(0),
                        LiARatsTb1 to byteArrayOf(0x00),
                        LiAHistoricalBytes to ByteArray(0),
                    ),
                )
            }
            if (lastActiveUid != null && uidMatches(lastActiveUid)) {
                setConfig(listOf(LaNfcid1 to generateRandomRid(excluding = lastActiveUid)))
            }
        }
        if (lastActiveUid != null && uidMatches(lastActiveUid)) {
            pollingControl.withPaused {
                setConfig(listOf(LaNfcid1 to generateRandomRid(excluding = lastActiveUid)))
                Thread.sleep(120)
                if (uidMatches(lastActiveUid)) {
                    throw NfcEmulationException(context.getString(R.string.raw_uid_not_restored))
                }
            }
        }
        if (wasRawRoutingPending) {
            triggerNfcServiceRoutingRecommit()
        }
        clearPendingSnapshot()
    }

    private fun applyHostRoutingIfRequested(oemError: String? = null) {
        if (!shouldRouteToHost()) {
            restoreRoutingIfNeeded()
            lastRoutingStatus = "disabled"
            return
        }

        val (liveEntries, readError) = readLiveRoutingTable()
        if (liveEntries != null && liveEntries.isNotEmpty()) {
            val baseEntries = if (hasPendingRoutingRestore) {
                loadRoutingSnapshot()
            } else {
                saveRoutingSnapshot(liveEntries)
                liveEntries
            }
            val hostEntries = rewriteRoutingForHost(baseEntries)
            val setResult = runCatching { sendRoutingTable(hostEntries) }
            if (setResult.isSuccess) {
                lastRoutingStatus = "NCI RF_SET_LISTEN_MODE_ROUTING OK (${hostEntries.size} entries)"
                return
            }
            runCatching { sendRoutingTable(baseEntries) }
            clearRoutingSnapshot()
            val setErr = setResult.exceptionOrNull()?.message ?: "SET failed"
            val fallbackStatus = tryOverrideRoutingTable("DH", "DH")
            lastRoutingStatus = "OEM(${oemError ?: "n/a"}); NCI SET failed ($setErr); $fallbackStatus"
            return
        }

        // On devices like Samsung SM-A5360 where RF_GET_LISTEN_MODE_ROUTING gets RSP OK without NTF,
        // send a minimal DH routing table (Tech A -> DH, ISO-DEP -> DH) and restore via NfcService
        // routing re-commit on deactivate().
        val minimalDhEntries = listOf(
            NciRoutingEntry(RoutingTypeProtocol.toByte(), byteArrayOf(NfceeDh, 0x39, ProtocolIsoDep)),
            NciRoutingEntry(RoutingTypeTech.toByte(), byteArrayOf(NfceeDh, 0x39, TechNfcA)),
        )
        val minimalSetResult = runCatching { sendRoutingTable(minimalDhEntries) }
        if (minimalSetResult.isSuccess) {
            saveRoutingSnapshot(emptyList())
            lastRoutingStatus = "NCI RF_SET_LISTEN_MODE_ROUTING OK (minimal DH; OEM: ${oemError ?: "n/a"})"
            return
        }

        val fallbackStatus = tryOverrideRoutingTable("DH", "DH")
        lastRoutingStatus = "OEM(${oemError ?: "n/a"}); ${readError ?: "NCI GET"}; " +
            "NCI minimal SET(${minimalSetResult.exceptionOrNull()?.message}); $fallbackStatus"
    }

    private fun restoreRoutingIfNeeded() {
        if (hasPendingRoutingRestore) {
            val saved = loadRoutingSnapshot()
            if (saved.isNotEmpty()) {
                runCatching { sendRoutingTable(saved) }
            }
            clearRoutingSnapshot()
        }
        clearOverrideRoutingTable()
        lastRoutingStatus = "restored"
    }

    private fun tryOemOverwriteRoutingTable(
        protocol: Int,
        technology: Int,
        emptyAid: Int,
        sc: Int,
    ): Result<String> {
        val nfcAdapter = adapter ?: return Result.failure(NfcEmulationException("no adapter"))
        return runCatching {
            val ext = findMethod(NfcAdapter::class.java, "getNfcOemExtension").invoke(nfcAdapter)
                ?: throw NfcEmulationException("NfcOemExtension is null")
            val fourArg = runCatching {
                findMethod(
                    ext.javaClass,
                    "overwriteRoutingTable",
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                )
            }.getOrNull()
            if (fourArg != null) {
                fourArg.invoke(ext, protocol, technology, emptyAid, sc)
                "NfcOemExtension.overwriteRoutingTable($protocol,$technology,$emptyAid,$sc) OK"
            } else {
                val threeArg = findMethod(
                    ext.javaClass,
                    "overwriteRoutingTable",
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                    Int::class.javaPrimitiveType!!,
                )
                threeArg.invoke(ext, protocol, technology, emptyAid)
                "NfcOemExtension.overwriteRoutingTable($protocol,$technology,$emptyAid) OK"
            }
        }
    }

    private fun restoreOemRouting() {
        runCatching {
            tryOemOverwriteRoutingTable(
                protocol = CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DEFAULT,
                technology = CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DEFAULT,
                emptyAid = CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_DEFAULT,
                sc = CardEmulation.PROTOCOL_AND_TECHNOLOGY_ROUTE_UNSET,
            )
        }
        preferences.edit().putBoolean(RawOemRoutingOverrideKey, false).commit()
        lastRoutingStatus = "restored"
    }

    private fun triggerNfcServiceRoutingRecommit() {
        val nfcAdapter = adapter ?: return
        val committed = runCatching {
            val ext = findMethod(NfcAdapter::class.java, "getNfcOemExtension").invoke(nfcAdapter) ?: return@runCatching false
            findMethod(ext.javaClass, "forceRoutingTableCommit").invoke(ext)
            true
        }.getOrDefault(false)
        if (committed) return

        val fgActivity = pollingControl.currentActivity() ?: return
        if (!fgActivity.hasWindowFocus()) return
        runCatching {
            val set = findMethod(
                NfcAdapter::class.java,
                "setDiscoveryTechnology",
                Activity::class.java,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
            )
            val reset = findMethod(NfcAdapter::class.java, "resetDiscoveryTechnology", Activity::class.java)
            set.invoke(nfcAdapter, fgActivity, 0, 0)
            reset.invoke(nfcAdapter, fgActivity)
        }
    }

    private fun sendRoutingTable(entries: List<NciRoutingEntry>) {
        buildSetRoutingPayloads(entries).forEach { payload ->
            val rsp = transport.command(RfManagementGroup, RfSetListenModeRouting, payload)
            val status = rsp.firstOrNull()?.toInt()?.and(0xFF)
            if (status != 0) {
                throw NfcEmulationException("RF_SET_LISTEN_MODE_ROUTING failed: 0x%02X".format(status ?: -1))
            }
        }
    }

    private fun tryOverrideRoutingTable(protocol: String?, technology: String?): String {
        val nfcAdapter = adapter ?: return "overrideRoutingTable: no adapter"
        val fgActivity = pollingControl.currentActivity()
            ?: return "overrideRoutingTable: no foreground activity"
        return runCatching {
            val ce = CardEmulation.getInstance(nfcAdapter)
            val method = findMethod(
                ce.javaClass,
                "overrideRoutingTable",
                Activity::class.java,
                String::class.java,
                String::class.java,
            )
            method.invoke(ce, fgActivity, protocol, technology)
            "CardEmulation.overrideRoutingTable($protocol, $technology) OK"
        }.getOrElse { error ->
            "overrideRoutingTable unavailable: ${error.cause?.message ?: error.message}"
        }
    }

    private fun clearOverrideRoutingTable() {
        val nfcAdapter = adapter ?: return
        val fgActivity = pollingControl.currentActivity() ?: return
        runCatching {
            val ce = CardEmulation.getInstance(nfcAdapter)
            runCatching {
                findMethod(ce.javaClass, "recoverRoutingTable", Activity::class.java).invoke(ce, fgActivity)
            }.onFailure {
                findMethod(
                    ce.javaClass,
                    "overrideRoutingTable",
                    Activity::class.java,
                    String::class.java,
                    String::class.java,
                ).invoke(ce, fgActivity, null, null)
            }
        }
    }

    private fun saveRoutingSnapshot(entries: List<NciRoutingEntry>) {
        val hex = encodeRoutingEntries(entries).toHex()
        preferences.edit()
            .putString(RawRoutingSnapshotKey, hex)
            .putBoolean(RawRoutingRestorePendingKey, true)
            .commit()
    }

    private fun loadRoutingSnapshot(): List<NciRoutingEntry> {
        val hex = preferences.getString(RawRoutingSnapshotKey, null) ?: return emptyList()
        return runCatching { decodeRoutingEntries(hex.hexToBytes()) }.getOrDefault(emptyList())
    }

    private fun clearRoutingSnapshot() {
        preferences.edit()
            .remove(RawRoutingSnapshotKey)
            .putBoolean(RawRoutingRestorePendingKey, false)
            .commit()
    }

    private fun setProfile(uid: ByteArray, params: NfcAParams) {
        setConfig(
            listOf(
                NfccConfigControl to byteArrayOf(params.configControl),
                LaBitFrameSdd to byteArrayOf(params.bitFrameSdd),
                LaPlatformConfig to byteArrayOf(params.platformConfig),
                LaSelInfo to byteArrayOf(params.selInfo),
                LaNfcid1 to uid,
                LiARatsTb1 to byteArrayOf(params.rats),
            ),
        )
    }

    private fun generateRandomRid(excluding: ByteArray?): ByteArray {
        val bytes = ByteArray(4)
        do {
            Random.nextBytes(bytes)
            bytes[0] = 0x08
        } while (excluding != null && bytes.contentEquals(excluding))
        return bytes
    }

    private fun setPreferredConfiguration(uid: ByteArray, config: CardEmulationConfig) {
        if (config.isUidOnly) {
            setConfig(listOf(LaNfcid1 to uid))
            requireUid(uid, R.string.raw_uid_only_not_retained)
            return
        }
        if (config.preset == EmulationProfilePreset.Auto && RawNfcDeviceCatalog.prefersUidOnly) {
            val uidOnlyWorked = runCatching {
                setConfig(listOf(LaNfcid1 to uid))
                requireUid(uid, R.string.raw_uid_only_not_retained)
            }.isSuccess
            if (uidOnlyWorked) return
        }
        val params = requireNotNull(config.resolveParams(RawNfcDeviceCatalog.defaultParams))
        setProfile(uid, params)
    }

    private fun readCompleteSnapshot(): Map<Int, ByteArray> {
        val values = linkedMapOf<Int, ByteArray>()
        runCatching { values.putAll(getConfig(SnapshotParameters)) }
        for (parameter in SnapshotParameters) {
            if (parameter !in values) {
                runCatching { values.putAll(getConfig(listOf(parameter))) }
            }
        }
        val missing = RequiredSnapshotParameters.filterNot(values::containsKey)
        if (missing.isNotEmpty()) {
            val parameters = missing.joinToString { "0x%02X".format(it) }
            throw NfcEmulationException(context.getString(R.string.raw_snapshot_parameters_missing, parameters))
        }
        return values
    }

    private fun setConfig(parameters: List<Pair<Int, ByteArray>>) {
        val size = 1 + parameters.sumOf { 2 + it.second.size }
        val payload = ByteArray(size)
        payload[0] = parameters.size.toByte()
        var offset = 1
        parameters.forEach { (id, value) ->
            payload[offset++] = id.toByte()
            payload[offset++] = value.size.toByte()
            value.copyInto(payload, offset)
            offset += value.size
        }
        val response = transport.command(CoreSetConfig, payload)
        val status = response.firstOrNull()?.toInt()?.and(0xFF)
            ?: throw NfcEmulationException(context.getString(R.string.raw_set_config_empty))
        if (status != 0) {
            val rejected = if (response.size >= 2) {
                response.drop(2).joinToString { "0x%02X".format(it.toInt() and 0xFF) }
            } else {
                context.getString(R.string.raw_unknown_parameters)
            }
            throw NfcEmulationException(context.getString(R.string.raw_set_config_failed, status, rejected))
        }
    }

    private fun getConfig(ids: List<Int>): Map<Int, ByteArray> {
        val request = byteArrayOf(ids.size.toByte(), *ids.map(Int::toByte).toByteArray())
        val response = transport.command(CoreGetConfig, request)
        if (response.size < 2) throw NfcEmulationException(context.getString(R.string.raw_get_config_malformed))
        val status = response[0].toInt() and 0xFF
        if (status != 0) throw NfcEmulationException(context.getString(R.string.raw_get_config_failed, status))

        val count = response[1].toInt() and 0xFF
        var offset = 2
        return buildMap {
            repeat(count) {
                if (offset + 2 > response.size) {
                    throw NfcEmulationException(context.getString(R.string.raw_config_truncated))
                }
                val id = response[offset++].toInt() and 0xFF
                val length = response[offset++].toInt() and 0xFF
                if (offset + length > response.size) {
                    throw NfcEmulationException(context.getString(R.string.raw_parameter_truncated, id))
                }
                put(id, response.copyOfRange(offset, offset + length))
                offset += length
            }
        }
    }

    private fun uidMatches(uid: ByteArray): Boolean =
        runCatching { getConfig(listOf(LaNfcid1))[LaNfcid1]?.contentEquals(uid) == true }.getOrDefault(false)

    private fun requireUid(uid: ByteArray, @StringRes messageRes: Int) {
        if (!uidMatches(uid)) throw NfcEmulationException(context.getString(messageRes))
    }

    private fun fieldResetDelayMillis(): Long =
        if (shouldRestartDiscovery()) NfcFieldResetDelayMillis else 0L

    private fun savePendingSnapshot(snapshot: Map<Int, ByteArray>) {
        val serialized = snapshot.entries.joinToString(";") { (id, value) ->
            "%02X=%s".format(id, value.toHex())
        }
        check(
            preferences.edit()
                .putString(RawSnapshotKey, serialized)
                .putBoolean(RawRestorePendingKey, true)
                .commit(),
        ) { context.getString(R.string.raw_snapshot_save_failed) }
    }

    private fun loadSnapshot(): Map<Int, ByteArray> {
        val serialized = preferences.getString(RawSnapshotKey, null) ?: return emptyMap()
        return serialized.split(';').filter(String::isNotBlank).associate { item ->
            val (id, value) = item.split('=', limit = 2)
            id.toInt(16) to value.hexToBytes()
        }
    }

    private fun clearPendingSnapshot() {
        check(
            preferences.edit()
                .remove(RawSnapshotKey)
                .remove(RawLastActiveUidKey)
                .putBoolean(RawRestorePendingKey, false)
                .commit(),
        ) { context.getString(R.string.raw_snapshot_clear_failed) }
    }

    private fun ensureNfcEnabled() {
        if (adapter == null) throw NfcEmulationException(context.getString(R.string.nfc_unavailable))
        if (!adapter.isEnabled) throw NfcEmulationException(context.getString(R.string.nfc_turn_on_to_activate))
    }
}

private class RawNciTransport(private val context: Context, private val adapter: NfcAdapter?) {
    private val callbackType by lazy { Class.forName("android.nfc.NfcAdapter\$NfcVendorNciCallback") }

    val isSupported: Boolean
        get() = adapter != null && runCatching {
            callbackType
            findMethod(NfcAdapter::class.java, "sendVendorNciMessage",
                Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!, ByteArray::class.java)
            findMethod(NfcAdapter::class.java, "registerNfcVendorNciCallback", Executor::class.java, callbackType)
            findMethod(NfcAdapter::class.java, "unregisterNfcVendorNciCallback", callbackType)
        }.isSuccess

    fun command(oid: Int, payload: ByteArray): ByteArray = command(CoreGroup, oid, payload)

    fun command(gid: Int, oid: Int, payload: ByteArray): ByteArray =
        commandWithNotifications(gid, oid, payload, ntfTimeoutMillis = 0L).first

    fun commandWithNotifications(
        gid: Int,
        oid: Int,
        payload: ByteArray,
        ntfTimeoutMillis: Long = 800L,
    ): Pair<ByteArray, List<ByteArray>> {
        val nfcAdapter = adapter ?: throw NfcEmulationException(context.getString(R.string.nfc_unavailable))
        try {
            val register = findMethod(
                NfcAdapter::class.java,
                "registerNfcVendorNciCallback",
                Executor::class.java,
                callbackType,
            )
            val unregister = findMethod(NfcAdapter::class.java, "unregisterNfcVendorNciCallback", callbackType)
            val send = findMethod(
                NfcAdapter::class.java,
                "sendVendorNciMessage",
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                Int::class.javaPrimitiveType!!,
                ByteArray::class.java,
            )
            val response = AtomicReference<ByteArray>()
            val notifications = Collections.synchronizedList(mutableListOf<ByteArray>())
            val rspLatch = CountDownLatch(1)
            val ntfDoneLatch = CountDownLatch(1)
            val callback = Proxy.newProxyInstance(callbackType.classLoader, arrayOf(callbackType)) { proxy, method, args ->
                when (method.name) {
                    "onVendorNciResponse" -> {
                        val rGid = args?.getOrNull(0) as? Int
                        val rOid = args?.getOrNull(1) as? Int
                        val bytes = args?.getOrNull(2) as? ByteArray
                        if (rGid == gid && rOid == oid && bytes != null) {
                            response.set(bytes.copyOf())
                            rspLatch.countDown()
                        }
                        null
                    }
                    "onVendorNciNotification" -> {
                        val nGid = args?.getOrNull(0) as? Int
                        val nOid = args?.getOrNull(1) as? Int
                        val bytes = args?.getOrNull(2) as? ByteArray
                        if (nGid == gid && nOid == oid && bytes != null) {
                            val copy = bytes.copyOf()
                            notifications.add(copy)
                            if (copy.firstOrNull()?.toInt()?.and(0xFF) == 0) {
                                ntfDoneLatch.countDown()
                            }
                        }
                        null
                    }
                    "toString" -> "PixelCardEmulatorRawNciCallback"
                    "hashCode" -> System.identityHashCode(proxy)
                    "equals" -> proxy === args?.getOrNull(0)
                    else -> null
                }
            }

            register.invoke(nfcAdapter, Executor(Runnable::run), callback)
            try {
                val frameworkStatus = send.invoke(
                    nfcAdapter,
                    MessageTypeCommand,
                    gid,
                    oid,
                    payload,
                ) as? Int
                if (frameworkStatus != 0) {
                    throw NfcEmulationException(context.getString(R.string.raw_framework_rejected, frameworkStatus))
                }
                if (!rspLatch.await(ResponseTimeoutSeconds, TimeUnit.SECONDS)) {
                    throw NfcEmulationException(context.getString(R.string.raw_timeout))
                }
                val rspBytes = response.get() ?: throw NfcEmulationException(context.getString(R.string.raw_no_response))
                if (ntfTimeoutMillis > 0L && rspBytes.firstOrNull()?.toInt()?.and(0xFF) == 0) {
                    ntfDoneLatch.await(ntfTimeoutMillis, TimeUnit.MILLISECONDS)
                }
                val ntfSnapshot = synchronized(notifications) { notifications.toList() }
                return rspBytes to ntfSnapshot
            } finally {
                runCatching { unregister.invoke(nfcAdapter, callback) }
            }
        } catch (error: NfcEmulationException) {
            throw error
        } catch (error: Throwable) {
            throw NfcEmulationException(context.getString(R.string.raw_communication_failed), error)
        }
    }
}

internal class PollingControl(private val context: Context, private val adapter: NfcAdapter?) {
    private var activity = WeakReference<Activity>(null)

    fun setActivity(value: Activity?) {
        activity = WeakReference(value)
    }

    fun currentActivity(): Activity? = activity.get()

    fun <T> withPaused(minimumPauseMillis: Long = 0, block: () -> T): T =
        runPaused(pause(), minimumPauseMillis, block)

    fun <T> withBestEffortPause(minimumPauseMillis: Long = 0, block: () -> T): T {
        val resume = runCatching(::pause).getOrNull() ?: return block()
        return runPaused(resume, minimumPauseMillis, block)
    }

    private fun <T> runPaused(resume: () -> Unit, minimumPauseMillis: Long, block: () -> T): T {
        val pausedAt = System.nanoTime()
        return try {
            block()
        } finally {
            val elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - pausedAt)
            val remainingMillis = minimumPauseMillis - elapsedMillis
            try {
                if (remainingMillis > 0) Thread.sleep(remainingMillis)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
            } finally {
                resume()
            }
        }
    }

    private fun pause(): () -> Unit {
        val nfcAdapter = adapter ?: throw NfcEmulationException(context.getString(R.string.nfc_unavailable))
        if (RawNfcDeviceCatalog.prefersDiscoveryTechnology) return pauseWithDiscoveryTechnology(nfcAdapter)

        runCatching {
            val extension = findMethod(NfcAdapter::class.java, "getNfcOemExtension").invoke(nfcAdapter)
                ?: error("No NFC OEM extension")
            val pause = findMethod(extension.javaClass, "pausePolling", Long::class.javaPrimitiveType!!)
            val resume = findMethod(extension.javaClass, "resumePolling")
            checkPauseStatus(pause.invoke(extension, PollingPauseMillis))
            return { checkPauseStatus(resume.invoke(extension)) }
        }

        if (RawNfcDeviceCatalog.allowsDiscoveryTechnologyFallback) {
            return pauseWithDiscoveryTechnology(nfcAdapter)
        }
        throw NfcEmulationException(context.getString(R.string.raw_no_pause_api))
    }

    private fun pauseWithDiscoveryTechnology(nfcAdapter: NfcAdapter): () -> Unit {
        val foregroundActivity = activity.get()
            ?: throw NfcEmulationException(context.getString(R.string.raw_foreground_activity_required))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!foregroundActivity.hasWindowFocus() && System.nanoTime() < deadline) Thread.sleep(50)
        if (!foregroundActivity.hasWindowFocus()) {
            throw NfcEmulationException(context.getString(R.string.raw_app_not_foreground))
        }
        val set = findMethod(
            NfcAdapter::class.java,
            "setDiscoveryTechnology",
            Activity::class.java,
            Int::class.javaPrimitiveType!!,
            Int::class.javaPrimitiveType!!,
        )
        val reset = findMethod(NfcAdapter::class.java, "resetDiscoveryTechnology", Activity::class.java)
        set.invoke(nfcAdapter, foregroundActivity, 0, 0)
        return { reset.invoke(nfcAdapter, foregroundActivity) }
    }

    private fun checkPauseStatus(value: Any?) {
        if (value is Int && value !in setOf(1, 2)) {
            throw NfcEmulationException(context.getString(R.string.raw_polling_state_failed, value))
        }
    }
}
