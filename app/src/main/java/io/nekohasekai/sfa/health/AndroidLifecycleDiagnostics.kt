package io.nekohasekai.sfa.health

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.os.Build
import android.os.Process
import android.os.SystemClock
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.utils.AppEventLog
import io.nekohasekai.sfa.bg.WatchdogProbeRunner
import io.nekohasekai.sfa.bg.WatchdogProbeResult
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** Short serial state lock. OS history, Room writes and file logging never run under it. */
object AndroidLifecycleDiagnostics {
    private var marker: ServiceSessionMarker? = null
    private var ledger: ServiceRecoveryLedger? = null
    private var diagnostics: RecoveryDiagnostics? = null
    private var previous = ExitAssessment()
    private var serviceTicket: RestorationTicket? = null
    private var networkTicket: RestorationTicket? = null
    private var vpnMode = false
    private var idleMode: Boolean? = null
    private var context: HealthContext? = null
    private var revision = 0L
    private var lifecycleRevision = 0L
    private val recent = ArrayDeque<RecoveryDiagnosticSummary>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val markerWrites = Channel<String>(Channel.CONFLATED)
    private val logs = Channel<String>(64)
    private var historyJob: Job? = null
    // A hung Binder call retains the one real worker; a new session cannot queue another one.
    private val historyRunner = WatchdogProbeRunner(workers = ThreadPoolExecutor(1, 1, 0,
        TimeUnit.MILLISECONDS, SynchronousQueue(), { Thread(it, "Howl exit history").apply { isDaemon = true } }))
    init {
        ioScope.launch { for (value in markerWrites) runCatching { Settings.serviceSessionMarker = value } }
        ioScope.launch { for (value in logs) runCatching { AppEventLog.log("reliability", value) } }
    }

    /** Called on startup IO, never Main; only the initial private marker read precedes core startup. */
    fun start(kind: SessionStartKind) {
        val intentRevision = synchronized(this) { ++lifecycleRevision }
        val elapsed = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val processName = if (Build.VERSION.SDK_INT >= 28) android.app.Application.getProcessName()
            else Application.application.packageName
        val prior = synchronized(this) { marker } ?: runCatching {
            ServiceSessionMarkerCodec.decode(Settings.serviceSessionMarker)
        }.getOrNull()
        val created = ServiceSessionMarker.create(Process.myPid(), processName, wall, elapsed, kind)
        synchronized(this) {
            if (lifecycleRevision != intentRevision) return
            historyJob?.cancel()
            historyJob = null
            marker = created
            ledger = ServiceRecoveryLedger(created.sessionId, kind)
            diagnostics = RecoveryDiagnostics(created.sessionId)
            previous = ServiceRecoveryLedger.assessPrevious(prior, emptyList(), Process.myPid(), processName,
                wall, elapsed, Build.VERSION.SDK_INT >= 30)
            context = null
            revision++
            recent.clear()
            serviceTicket = ledger?.beginServiceRestoration(elapsed)
            networkTicket = ledger?.beginNetworkRestoration(elapsed)
            vpnMode = false
            idleMode = null
            persistMarker()
            logs.trySend("startKind=${kind.name} previousExitKind=${previous.kind.name} previousExitReason=${previous.reason.name}")
            if (Build.VERSION.SDK_INT >= 30 && previous.kind == ExitAssessmentKind.UNKNOWN && prior != null) {
                historyJob = ioScope.launch {
                    val records = AtomicReference<List<ProcessExitRecord>>(emptyList())
                    val outcome = historyRunner.run(8_000) { records.set(readHistory(prior.pid)); true }
                    if (outcome == WatchdogProbeResult.Reachable) {
                        val assessment = ServiceRecoveryLedger.assessPrevious(prior, records.get(), Process.myPid(), processName,
                            wall, elapsed, historySupported = true)
                        synchronized(this@AndroidLifecycleDiagnostics) {
                            if (marker?.sessionId == created.sessionId && marker?.plannedStop == PlannedStop.ACTIVE && isActive) {
                                previous = assessment
                                logs.trySend(buildString {
                                    append("previousExitKind=${assessment.kind.name} previousExitReason=${assessment.reason.name}")
                                    assessment.exitStatus?.let { append(" previousExitStatus=$it") }
                                    assessment.previousSessionAgeMs?.let { append(" previousSessionAgeMs=$it") }
                                    assessment.sinceNetworkChangeMs?.let { append(" previousExitSinceNetworkChangeMs=$it") }
                                    assessment.sinceDozeChangeMs?.let { append(" previousExitSinceDozeChangeMs=$it") }
                                })
                            }
                        }
                    }
                }
            }
        }
    }
    @androidx.annotation.RequiresApi(30)
    private fun readHistory(pid: Int): List<ProcessExitRecord> = Application.application.getSystemService(ActivityManager::class.java)
        .getHistoricalProcessExitReasons(null, pid, 32).take(32).map {
            val reason = when (it.reason) {
                ApplicationExitInfo.REASON_EXIT_SELF -> ExitReason.EXIT_SELF
                ApplicationExitInfo.REASON_SIGNALED -> ExitReason.SIGNALED
                ApplicationExitInfo.REASON_LOW_MEMORY -> ExitReason.LOW_MEMORY
                ApplicationExitInfo.REASON_CRASH -> ExitReason.CRASH
                ApplicationExitInfo.REASON_CRASH_NATIVE -> ExitReason.NATIVE_CRASH
                ApplicationExitInfo.REASON_ANR -> ExitReason.ANR
                ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> ExitReason.INITIALIZATION_FAILURE
                ApplicationExitInfo.REASON_PERMISSION_CHANGE -> ExitReason.PERMISSION_CHANGE
                ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> ExitReason.EXCESSIVE_RESOURCE
                ApplicationExitInfo.REASON_USER_REQUESTED -> ExitReason.USER_REQUESTED
                ApplicationExitInfo.REASON_USER_STOPPED -> ExitReason.USER_STOPPED
                ApplicationExitInfo.REASON_DEPENDENCY_DIED -> ExitReason.DEPENDENCY_DIED
                ApplicationExitInfo.REASON_OTHER -> ExitReason.OTHER
                ApplicationExitInfo.REASON_FREEZER ->
                    if (Build.VERSION.SDK_INT >= 33) ExitReason.FREEZER else ExitReason.UNKNOWN
                ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE ->
                    if (Build.VERSION.SDK_INT >= 34) ExitReason.PACKAGE_STATE_CHANGE else ExitReason.UNKNOWN
                ApplicationExitInfo.REASON_PACKAGE_UPDATED ->
                    if (Build.VERSION.SDK_INT >= 34) ExitReason.PACKAGE_UPDATED else ExitReason.UNKNOWN
                else -> ExitReason.UNKNOWN
            }
            val status = when (reason) {
                ExitReason.SIGNALED, ExitReason.EXIT_SELF -> it.status
                else -> null
            }
            ProcessExitRecord(it.pid, it.processName, it.timestamp, reason, status)
        }
    private fun persistMarker() {
        marker?.let { ServiceSessionMarkerCodec.encode(it) }?.let { markerWrites.trySend(it) }
    }
    @Synchronized fun coreReady() {
        val active = ledger ?: return
        if (active.coreReady(SystemClock.elapsedRealtime())) {
            logs.trySend("serviceMilestone=CORE_READY elapsedMs=${active.snapshot().startup.coreReadyMs}")
        }
    }

    @Synchronized fun serviceRunning(usesVpn: Boolean) {
        val active = ledger ?: return
        val pending = serviceTicket ?: return
        if (!active.serviceRunning(pending, SystemClock.elapsedRealtime())) return
        serviceTicket = null
        vpnMode = usesVpn
        logs.trySend("serviceMilestone=SERVICE_READY elapsedMs=${active.snapshot().startup.serviceReadyMs}")
    }

    @Synchronized fun physicalNetworkChanged() {
        val current = marker ?: return
        if (current.plannedStop != PlannedStop.ACTIVE && current.plannedStop != PlannedStop.RELOAD) return
        val now = SystemClock.elapsedRealtime()
        marker = current.copy(lastNetworkChangeElapsedMs = now)
        persistMarker()
        networkTicket = ledger?.newNetworkPath(now)
    }

    @Synchronized fun dozeChanged(idle: Boolean) {
        val current = marker ?: return
        if (idleMode == idle || (current.plannedStop != PlannedStop.ACTIVE && current.plannedStop != PlannedStop.RELOAD)) return
        idleMode = idle
        marker = current.copy(lastDozeChangeElapsedMs = SystemClock.elapsedRealtime())
        persistMarker()
    }
    @Synchronized fun plannedReload() {
        marker = marker?.copy(plannedStop = PlannedStop.RELOAD)
        persistMarker()
        invalidate()
    }
    @Synchronized fun reloaded() {
        marker = marker?.copy(plannedStop = PlannedStop.ACTIVE)
        persistMarker()
        invalidate()
    }
    @Synchronized fun invalidate() {
        record(diagnostics?.transition(revision, RecoveryCause.NONE, RecoveryResult.CANCELLED, SystemClock.elapsedRealtime()).orEmpty())
        context = null
        revision++
    }
    @Synchronized fun observation(observation: HealthObservation, snapshot: HealthSnapshot, attempted: Boolean = false) {
        if (snapshot.context != observation.context) return
        val available = snapshot.assessment.state == HealthState.Available
        if (available && (snapshot.checking || (snapshot.checkedAt ?: -1L) < observation.startedAt)) return
        if (context != observation.context) {
            // Our automatic soft selection changes only selected; keep the active recovery episode.
            // Network/profile/config/manual changes cancel the old scope rather than attributing it to the new one.
            if (context?.copy(selected = observation.context.selected) != observation.context) invalidate()
            context = observation.context
        }
        val now = SystemClock.elapsedRealtime()
        val assessment = snapshot.assessment
        val cause = when (assessment.cause) {
            HealthCause.None -> RecoveryCause.NONE
            HealthCause.NoPhysicalNetwork -> RecoveryCause.NO_PHYSICAL_NETWORK
            HealthCause.CaptiveNetwork -> RecoveryCause.CAPTIVE_NETWORK
            HealthCause.PhysicalRequestsFailed -> RecoveryCause.PHYSICAL_REQUESTS_FAILED
            HealthCause.SelectedRequestsFailed -> RecoveryCause.SELECTED_REQUESTS_FAILED
            HealthCause.SystemNameResolution -> RecoveryCause.SYSTEM_NAME_RESOLUTION
            HealthCause.HttpsRequestFailed -> RecoveryCause.HTTPS_REQUEST_FAILED
            HealthCause.TlsHandshakeFailed -> RecoveryCause.TLS_HANDSHAKE_FAILED
            HealthCause.ProbeUnavailable -> RecoveryCause.PROBE_UNAVAILABLE
            HealthCause.UnsupportedExit -> RecoveryCause.UNSUPPORTED_EXIT
            HealthCause.ProfileInvalid -> RecoveryCause.PROFILE_INVALID
            HealthCause.EvidenceExpired -> RecoveryCause.EVIDENCE_EXPIRED
        }
        val verifiedVpn = vpnMode && assessment.httpStatusKnown
        if (available && (!vpnMode || verifiedVpn)) {
            val active = ledger
            val pending = networkTicket
            if (active != null && pending != null) {
                val firstVpnWasPending = active.snapshot().startup.firstVerifiedVpnMs == null
                if (active.networkConnected(pending, observation.startedAt, now, verifiedVpn = verifiedVpn)) {
                    networkTicket = null
                    val timings = active.snapshot()
                    if (verifiedVpn) logs.trySend("networkRestoration=VPN_VERIFIED elapsedMs=${timings.network.lastDurationMs}")
                    if (firstVpnWasPending) timings.startup.firstVerifiedVpnMs?.let {
                        logs.trySend("serviceMilestone=FIRST_VPN_VERIFIED elapsedMs=$it")
                    }
                }
            }
        } else if (!available && networkTicket == null) networkTicket = ledger?.beginNetworkRestoration(now)
        record(diagnostics?.transition(revision, cause,
            if (available) RecoveryResult.RECOVERED else if (assessment.state in setOf(HealthState.Unverified, HealthState.CheckUnavailable)) RecoveryResult.UNAVAILABLE else RecoveryResult.FAILED,
            now, attempted).orEmpty())
    }
    private fun record(summaries: List<RecoveryDiagnosticSummary>) {
        summaries.forEach {
            if (recent.size == 8) recent.removeFirst()
            recent.addLast(it)
            logs.trySend(it.allowlistedFields().entries.joinToString(" ") { (key, value) -> "$key=$value" })
        }
    }
    @Synchronized fun stop(reason: PlannedStop) {
        lifecycleRevision++
        historyJob?.cancel()
        historyJob = null
        marker = marker?.copy(plannedStop = reason)
        persistMarker()
        ledger?.stop(reason, SystemClock.elapsedRealtime())
        record(diagnostics?.stop(SystemClock.elapsedRealtime()).orEmpty())
        context = null
        revision++
    }
    @Synchronized fun summaries(): List<RecoveryDiagnosticSummary> = recent.toList()
    @Synchronized fun report() = io.nekohasekai.sfa.diagnostics.ReliabilityReport(
        HealthRuntime.view(), SystemClock.elapsedRealtime(), ledger?.snapshot(), previous, recent.toList())
}
