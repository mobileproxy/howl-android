package io.nekohasekai.sfa.bg

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.MutableLiveData
import go.Seq
import io.nekohasekai.libbox.CommandServer
import io.nekohasekai.libbox.CommandServerHandler
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.Notification
import io.nekohasekai.libbox.OverrideOptions
import io.nekohasekai.libbox.PlatformInterface
import io.nekohasekai.libbox.SystemProxyStatus
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.BuildConfig
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.compose.MainActivity
import io.nekohasekai.sfa.connections.SoftSwitch
import io.nekohasekai.sfa.connections.SoftSwitching
import io.nekohasekai.sfa.constant.Action
import io.nekohasekai.sfa.constant.Alert
import io.nekohasekai.sfa.constant.Status
import io.nekohasekai.sfa.database.ProfileManager
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.ktx.hasPermission
import io.nekohasekai.sfa.subscription.ConfigHardening
import io.nekohasekai.sfa.subscription.NodeSites
import io.nekohasekai.sfa.subscription.ProfileTags
import io.nekohasekai.sfa.utils.AppEventLog
import io.nekohasekai.sfa.utils.CoreLog
import io.nekohasekai.sfa.utils.DnsOverride
import io.nekohasekai.sfa.utils.RussiaList
import io.nekohasekai.sfa.utils.RussiaMode
import io.nekohasekai.sfa.utils.SplitTunnel
import io.nekohasekai.sfa.vendor.Vendor
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import java.io.File
import io.nekohasekai.sfa.profile.ProfileSafety
import io.nekohasekai.sfa.profile.SafeProfileStore
import io.nekohasekai.sfa.profile.ProfileFailure
import io.nekohasekai.sfa.database.Profile
import io.nekohasekai.sfa.health.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

class BoxService(private val service: Service, private val platformInterface: PlatformInterface) : CommandServerHandler {
    private val serviceMutex = Mutex()
    private val startIntent = ServiceStartIntent()
    private class AppliedCore(val profile: Long, val content: String, val options: () -> OverrideOptions)
    private var appliedCore: AppliedCore? = null
    @Volatile
    private var nativeStopRequested = false
    internal fun mayEstablishTunnel() = Settings.startedByUser && !nativeStopRequested
    companion object {
        private const val PROFILE_UPDATE_INTERVAL = 15L * 60 * 1000 // 15 minutes in milliseconds
        private const val TAG = "BoxService"

        /**
         * Жива ли служба В ЭТОМ процессе. Нужен [ServiceGuard]: в процессе, только что созданном
         * ради доставки будильника, флаг false по определению — это и есть надёжный признак
         * отсутствие подтверждённо запущенной службы, а не причину её остановки.
         */
        @Volatile
        var running = false
        @Volatile
        internal var activeInstance: BoxService? = null
            private set

        @Volatile private var diagnosticProtocols: Map<String, String> = emptyMap()
        fun diagnosticProtocol(tag: String?): String? = tag?.let { diagnosticProtocols[it] }

        fun start(kind: SessionStartKind = SessionStartKind.USER) {
            val intent =
                runBlocking {
                    withContext(Dispatchers.IO) {
                        Intent(Application.application, Settings.serviceClass()).putExtra("howl_start_kind", kind.name)
                    }
                }
            ContextCompat.startForegroundService(Application.application, intent)
        }

        fun stop() {
            Application.application.sendBroadcast(
                Intent(Action.SERVICE_CLOSE).setPackage(
                    Application.application.packageName,
                ),
            )
        }
    }

    var fileDescriptor: ParcelFileDescriptor? = null

    private val status = MutableLiveData(Status.Stopped)
    private val binder = ServiceBinder(status)
    private val notification = ServiceNotification(status, service)
    private lateinit var commandServer: CommandServer

    private var receiverRegistered = false
    private val receiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                when (intent.action) {
                    Action.SERVICE_CLOSE -> {
                        stopService()
                    }

                    PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED -> {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            serviceUpdateIdleMode()
                        }
                    }
                }
            }
        }

    private fun startCommandServer() {
        val commandServer = CommandServer(this, platformInterface)
        commandServer.start()
        this.commandServer = commandServer
    }

    private var lastProfileName = ""

    private suspend fun startService(ticket: Long) {
        val choices = io.nekohasekai.sfa.connections.SoftSwitching.choices
        choices.pause()
        try { startServiceWithSelectionPaused(ticket) } finally { choices.resume() }
    }

    private suspend fun startServiceWithSelectionPaused(ticket: Long) {
        try {
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_starting)
            }

            val selectedProfileId = Settings.selectedProfile
            if (selectedProfileId == -1L) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val profile = ProfileManager.get(selectedProfileId)
            if (profile == null) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }

            val prepared = ProfileSafety.prepare(profile)
            val rawContent = prepared.content
            if (rawContent.isBlank()) {
                stopAndAlert(Alert.EmptyConfiguration)
                return
            }
            // Домены-исключения подмешиваем на лету: файл профиля перезаписывается
            // при обновлении подписки, а локальный список должен это пережить.
            // ConfigHardening доводит ЛЮБОЙ профиль (в том числе чужой) до наших требований
            // по бесперебойности — иначе сторонняя подписка работала бы заметно хуже нашей.
            // Теги групп нужны сторожу для ступени «сменить сервер»: у чужого профиля они
            // называются иначе, чем у нашего, и зашивать их нельзя. scan внутри assembleConfig.
            val content = assembleConfig(rawContent)
            try { Libbox.checkConfig(content) }
            catch (e: Exception) {
                stopAndAlert(Alert.StartService, ProfileSafety.message(e), profileProblem = true)
                return
            }

            // Старт-событие с контекстом — чтобы в журнале сразу было видно версию, телефон и
            // какой профиль запущен. Это первое, что нужно при разборе присланного лога.
            AppEventLog.log(
                "старт",
                "Howl ${BuildConfig.VERSION_NAME} · ${Build.MANUFACTURER} ${Build.MODEL} · " +
                    "Android ${Build.VERSION.RELEASE} (SDK ${Build.VERSION.SDK_INT}) · " +
                    "профиль «${profile.name}» · автоподбор=${ProfileTags.auto ?: "нет"} · " +
                    // ★ Энергосбережение — ключ к «сторож молчал несколько часов»: без исключения
                    // система душит будильники, и фоновые проверки просто не выполняются. Раньше
                    // это приходилось только предполагать, теперь видно прямо в журнале.
                    "энергосбережение=${if (isIgnoringBatteryOptimizations()) "отключено (хорошо)" else "ВКЛЮЧЕНО (будильники душатся)"}",
            )

            lastProfileName = profile.name
            withContext(Dispatchers.Main) {
                notification.show(lastProfileName, R.string.status_starting)
            }

            DefaultNetworkMonitor.start()

            val launched = try {
                launchProfile(profile, prepared, content)
            } catch (e: Exception) {
                stopAndAlert(Alert.CreateService, startupMessage(e))
                return
            }
            AndroidLifecycleDiagnostics.coreReady()

            if (commandServer.needWIFIState()) {
                val wifiPermission =
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                        android.Manifest.permission.ACCESS_FINE_LOCATION
                    } else {
                        android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                    }
                if (!service.hasPermission(wifiPermission)) {
                    stopAndAlert(Alert.RequestLocationPermission)
                    return
                }
            }

            ProfileSafety.applied(profile, launched)
            val published = withContext(Dispatchers.Main) {
                if (!startIntent.current(ticket, Settings.startedByUser)) return@withContext false
                status.value = Status.Started
                activeInstance = this@BoxService
                running = true
                AndroidLifecycleDiagnostics.serviceRunning(usesVpn)
                ServiceGuard.schedule()
                notification.show(lastProfileName, R.string.status_started)
                notification.start()
                if (!startIntent.current(ticket, Settings.startedByUser)) {
                    notification.close()
                    return@withContext false
                }
                ConnectivityWatchdog.start()
                true
            }
            if (!published) return
            // Тихо подтягиваем свежий список «Режима Россия» (раз в сутки, неудача ни на что не
            // влияет — останемся на кэше или встроенном). Применится при следующей сборке конфига.
            if (Settings.russiaModeEnabled) {
                GlobalScope.launch(Dispatchers.IO) { runCatching { RussiaList.refresh() } }
            }
        } catch (e: Exception) {
            stopAndAlert(Alert.StartService, startupMessage(e), profileProblem = e is ProfileFailure && e.kind in setOf(ProfileFailure.Kind.INVALID, ProfileFailure.Kind.EMPTY))
            return
        }
    }

    /**
     * Единая сборка конфига перед запуском ядра. Вынесена в одно место НАМЕРЕННО: и первый
     * старт, и перезагрузка (serviceReload0) обязаны применять ОДНУ И ТУ ЖЕ цепочку, иначе
     * после reload часть настроек (закалка, DNS, теги для сторожа) молча пропадала бы до
     * перезапуска. Порядок: пользовательские правки (обход по доменам, выбор DNS) → закалка
     * (IPv6) → журнал ядра. Каждый шаг при сбое возвращает вход как есть.
     */
    private fun assembleConfig(rawContent: String): String {
        val content = CoreLog.apply(
            ConfigHardening.apply(
                DnsOverride.apply(
                    RussiaMode.apply(
                        SplitTunnel.apply(rawContent, Settings.splitTunnelDomains, Settings.splitTunnelMode),
                        Settings.russiaModeEnabled,
                    ),
                    Settings.dnsMode,
                    Settings.dnsCustomServer,
                ),
            ),
        )
        return content
    }

    override fun serviceStop() {
        nativeStopRequested = true
        // Конец работы службы в журнале раньше не отмечался: между «[старт]» и следующим
        // «[старт]» нельзя было понять, VPN работал всё это время или был выключён.
        // Формулировка отличается от штатного выключения (см. stopService) намеренно:
        // сюда приходит запрос ОТ ЯДРА, и в журнале эти два случая надо различать.
        AppEventLog.log("стоп", "остановлено ядром (перезагрузка конфигурации или сбой)")
        notification.close()
        status.postValue(Status.Starting)
        val pfd = fileDescriptor
        if (pfd != null) {
            pfd.close()
            fileDescriptor = null
        }
        closeService()
    }

    override fun serviceReload() {
        runBlocking {
            serviceReload0()
        }
    }

    /**
     * Перезагрузка ядра (профилактика подписки, смена настроек, починка сторожа). Сторож на это
     * время на паузе: туннеля в эти секунды нет, и «сбой» был бы ложным (Windows, 04.10.2026:
     * проверка посреди перезапуска ядра увела с рабочего узла). В журнал — длительность.
     */
    suspend fun serviceReload0() {
        serviceMutex.withLock {
            if (!Settings.startedByUser) return@withLock
            val choices = SoftSwitching.choices
            choices.pause()
            val startedAt = SystemClock.elapsedRealtime()
            ConnectivityWatchdog.pauseForReload()
            AndroidLifecycleDiagnostics.plannedReload()
            var applied = false
            try {
                applied = reloadCore()
            } finally {
                choices.resume()
                ConnectivityWatchdog.resumeAfterReload()
                if (Settings.startedByUser) AndroidLifecycleDiagnostics.reloaded()
                AppEventLog.log("ядро", "reloadApplied=$applied elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
            }
        }
    }

    private fun nativeReady(): Boolean? = if (activeInstance !== this || !running ||
        nativeStopRequested || status.value != Status.Started || !::commandServer.isInitialized) null
        else runCatching { commandServer.ready() }.getOrNull()

    internal fun watchdogCoreReady(): Boolean? {
        if (!serviceMutex.tryLock()) return null
        return try { nativeReady() } finally { serviceMutex.unlock() }
    }

    internal suspend fun recoverCore(ticket: SoftSwitch.Ticket, requireStopped: Boolean,
        current: () -> Boolean, onStart: () -> Unit) {
        serviceMutex.withLock {
            val choices = SoftSwitching.choices
            choices.recoverCore(ticket) reload@ {
                val applied = appliedCore ?: return@reload
                val path = DefaultNetworkMonitor.currentPath
                val network = path.network
                fun requested() = activeInstance === this && Settings.startedByUser && Settings.watchdogEnabled &&
                    choices.valid(ticket) && Settings.selectedProfile == applied.profile &&
                    !nativeStopRequested && DefaultNetworkMonitor.currentPath == path
                fun canRestart() = network != null && requested() &&
                    (!requireStopped || nativeReady() == false) &&
                    (!usesVpn || android.net.VpnService.prepare(service) == null) &&
                    DefaultNetworkMonitor.isLivePath(network) && requested()
                if (!current() || !canRestart()) return@reload
                withContext(NonCancellable) {
                    if (!current() || !canRestart()) return@withContext
                    ConnectivityWatchdog.pauseForReload(watchdog = true)
                    AndroidLifecycleDiagnostics.plannedReload()
                    try {
                        if (canRestart()) {
                            onStart()
                            val startedAt = SystemClock.elapsedRealtime()
                            val restarted = try {
                                commandServer.startOrReloadService(applied.content, applied.options())
                                true
                            } catch (_: Exception) { false }
                            AppEventLog.log("reliability",
                                "coreRecoveryApplied=$restarted elapsedMs=${SystemClock.elapsedRealtime() - startedAt}")
                        }
                    } finally {
                        if (activeInstance === this@BoxService && Settings.startedByUser) {
                            AndroidLifecycleDiagnostics.reloaded()
                            ConnectivityWatchdog.resumeAfterReload(watchdog = true)
                        }
                    }
                }
            }
        }
    }

    internal fun protectRecoverySocket(socket: java.net.Socket): Boolean =
        (service as? android.net.VpnService)?.protect(socket) ?: true

    internal val usesVpn: Boolean get() = service is android.net.VpnService

    private suspend fun reloadCore(): Boolean {
        val selectedProfileId = Settings.selectedProfile
        if (selectedProfileId == -1L) {
            stopAndAlert(Alert.EmptyConfiguration)
            return false
        }

        val profile = ProfileManager.get(selectedProfileId)
        if (profile == null) {
            stopAndAlert(Alert.EmptyConfiguration)
            return false
        }

        // Проверяем кандидата до обращения к работающему ядру и его остановки.
        val prepared = try {
            ProfileSafety.prepare(profile)
        } catch (e: Exception) {
            AppEventLog.log("профиль", ProfileSafety.message(e))
            return false
        }
        val content = try {
            assembleConfig(prepared.content).also { Libbox.checkConfig(it) }
        } catch (e: Exception) {
            AppEventLog.log("профиль", ProfileSafety.message(e))
            return false
        }
        val launched = try {
            launchProfile(profile, prepared, content)
        } catch (e: Exception) {
            stopAndAlert(Alert.CreateService, startupMessage(e))
            return false
        }
        lastProfileName = profile.name

        if (commandServer.needWIFIState()) {
            val wifiPermission =
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
                    android.Manifest.permission.ACCESS_FINE_LOCATION
                } else {
                    android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
                }
            if (!service.hasPermission(wifiPermission)) {
                stopAndAlert(Alert.RequestLocationPermission)
                return false
            }
        }
        ProfileSafety.applied(profile, launched)
        return true
    }

    private suspend fun launchProfile(profile: Profile, prepared: SafeProfileStore.Prepared, content: String): SafeProfileStore.Prepared {
        val current = ProfileManager.get(profile.id) ?: error("profile changed")
        check(Settings.selectedProfile == profile.id && current.typed.remoteURL == profile.typed.remoteURL)
        val redirect = Settings.autoRedirect
        val perApp = Vendor.isPerAppProxyAvailable() && Settings.perAppProxyEnabled
        val include = Settings.getEffectivePerAppProxyMode() == Settings.PER_APP_PROXY_INCLUDE
        val apps = if (perApp) Settings.getEffectivePerAppProxyList().toList() else emptyList()
        val ownPackage = Application.application.packageName
        fun options() = OverrideOptions().apply {
            autoRedirect = redirect
            if (perApp && include)
                includePackage = PlatformInterfaceWrapper.StringArray((apps + ownPackage).distinct().iterator())
            if (perApp && !include)
                excludePackage = PlatformInterfaceWrapper.StringArray((apps - ownPackage).iterator())
        }
        val accepted = io.nekohasekai.sfa.profile.ProfileLauncher.launch(
            prepared, content,
            { ProfileSafety.backup(profile) }, ::assembleConfig,
            { Libbox.checkConfig(it) }, { commandServer.startOrReloadService(it, options()) },
        )
        val acceptedContent = accepted.assembled
        appliedCore = AppliedCore(profile.id, acceptedContent, ::options)
        if (accepted.prepared.backup) {
            AppEventLog.log("профиль", Application.application.getString(R.string.profile_safe_backup))
        }
        ProfileTags.scan(acceptedContent)
        NodeSites.scan(acceptedContent)
        diagnosticProtocols = buildMap {
            val config = org.json.JSONObject(acceptedContent)
            for (key in listOf("outbounds", "endpoints")) {
                val items = config.optJSONArray(key) ?: continue
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    put(item.optString("tag"), item.optString("type"))
                }
            }
        }
        return accepted.prepared
    }

    override fun getSystemProxyStatus(): SystemProxyStatus? {
        val status = SystemProxyStatus()
        if (service is VPNService) {
            status.available = service.systemProxyAvailable
            status.enabled = service.systemProxyEnabled
        }
        return status
    }

    override fun setSystemProxyEnabled(isEnabled: Boolean) {
        serviceReload()
    }

    /**
     * Исключено ли приложение из энергосбережения. Именно от этого зависит, будут ли работать
     * фоновые проверки сторожа: без исключения система откладывает будильники, и в журнале
     * появляются многочасовые паузы между проверками.
     */
    @RequiresApi(Build.VERSION_CODES.M)
    private fun isIgnoringBatteryOptimizations(): Boolean = runCatching {
        Application.powerManager.isIgnoringBatteryOptimizations(Application.application.packageName)
    }.getOrDefault(false)

    @RequiresApi(Build.VERSION_CODES.M)
    private fun serviceUpdateIdleMode() {
        val idle = Application.powerManager.isDeviceIdleMode
        AndroidLifecycleDiagnostics.dozeChanged(idle)
        // ★ Вход/выход из Doze — в журнал. Это единственный способ отличить «сторож сломался» от
        // «система усыпила телефон и придержала будильники»: паузы между проверками должны
        // совпадать именно с окнами Doze.
        AppEventLog.log(
            "питание",
            if (idle) {
                "телефон уснул (Doze) — система придерживает фоновые проверки"
            } else {
                "телефон проснулся (вышли из Doze)"
            },
        )
        if (idle) {
            commandServer.pause()
        } else {
            commandServer.wake()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    private fun stopService(reason: PlannedStop = PlannedStop.USER) {
        if (status.value !in setOf(Status.Started, Status.Starting)) return
        // Fence before asynchronous cleanup: sticky/guard/start completion cannot revive explicit Off.
        startIntent.stop()
        Settings.startedByUser = false
        AndroidLifecycleDiagnostics.stop(reason)
        // ★ ШТАТНАЯ остановка — это ИМЕННО ЭТОТ путь: кнопка в приложении, действие в шторке,
        // отзыв разрешения VPN системой. Событие «[стоп]» писалось только в serviceStop(),
        // куда приходит запрос ОТ ЯДРА, — а он при обычном выключении не срабатывает. Из-за
        // этого журнал 07–09.08 показал 30 запусков и НИ ОДНОЙ остановки, и отличить
        // «человек выключил VPN на ночь» от «система убила службу» было нечем: 43% времени
        // простоя остались без объяснения. Теперь у каждого выключения есть своя строка,
        // но отсутствие записи само по себе не устанавливает причину остановки.
        AppEventLog.log("reliability", "plannedStop=${reason.name}")
        // Осознанная остановка: воскрешать не надо, будильник сторожа службы снимаем.
        running = false
        if (activeInstance === this) activeInstance = null
        ServiceGuard.cancel()
        status.value = Status.Stopping
        if (receiverRegistered) {
            service.unregisterReceiver(receiver)
            receiverRegistered = false
        }
        notification.close()
        ConnectivityWatchdog.stop()
        GlobalScope.launch(Dispatchers.IO) {
            serviceMutex.withLock {
            val pfd = fileDescriptor
            if (pfd != null) {
                pfd.close()
                fileDescriptor = null
            }
            DefaultNetworkMonitor.stop()
            if (::commandServer.isInitialized) {
                closeService()
                commandServer.close()
            }
            Settings.startedByUser = false
            withContext(Dispatchers.Main) {
                status.value = Status.Stopped
                service.stopSelf()
            }
            }
        }
    }

    private fun closeService() {
        val choices = io.nekohasekai.sfa.connections.SoftSwitching.choices
        choices.pause()
        try {
            runCatching { commandServer.closeService() }.onFailure {
                commandServer.setError("android: close service: ${it.message}")
            }
        } finally { choices.resume() }
    }

    private fun startupMessage(error: Exception): String = when {
        error is ProfileFailure && error.kind == ProfileFailure.Kind.STORAGE -> service.getString(R.string.health_profile_storage_failed)
        error is ProfileFailure -> ProfileSafety.message(error)
        else -> service.getString(R.string.health_service_start_failed)
    }

    private suspend fun stopAndAlert(type: Alert, message: String? = null, profileProblem: Boolean = type == Alert.EmptyConfiguration) {
        // ★ Этот путь останавливал службу МОЛЧА: ни строки в журнале, только всплывающее
        // предупреждение в приложении, которого человек не видит, если оно свёрнуто. Снаружи
        // это неотличимо от убийства системой — «VPN сам выключился». Сюда попадают неудачный
        // перезапуск конфигурации, отказ создать туннель, пустой профиль: всё то, что стоит
        // разбирать по журналу, а не гадать.
        AppEventLog.log("стоп", "остановлено из-за ошибки: $type${message?.let { " — $it" } ?: ""}")
        running = false
        if (activeInstance === this) activeInstance = null
        AndroidLifecycleDiagnostics.stop(if (Settings.startedByUser) PlannedStop.FAILURE else PlannedStop.USER)
        startIntent.stop()
        ServiceGuard.cancel()
        Settings.startedByUser = false
        ConnectivityWatchdog.stop()
        if (profileProblem) HealthRuntime.monitor.profileProblem()
        val pfd = fileDescriptor
        if (pfd != null) {
            pfd.close()
            fileDescriptor = null
        }
        DefaultNetworkMonitor.stop()
        if (::commandServer.isInitialized) {
            closeService()
            commandServer.close()
        }
        withContext(Dispatchers.Main) {
            if (receiverRegistered) {
                service.unregisterReceiver(receiver)
                receiverRegistered = false
            }
            notification.close()
            binder.broadcast { callback ->
                callback.onServiceAlert(type.ordinal, message)
            }
            status.value = Status.Stopped
            service.stopSelf()
        }
    }

    @OptIn(DelicateCoroutinesApi::class)
    @Suppress("SameReturnValue")
    internal fun onStartCommand(intent: Intent? = null): Int {
        if (status.value != Status.Stopped) return Service.START_STICKY
        val kind = if (intent == null) SessionStartKind.STICKY else
            SessionStartKind.entries.firstOrNull { it.name == intent.getStringExtra("howl_start_kind") } ?: SessionStartKind.USER
        if (!ServiceStartPolicy.admitted(kind, Settings.startedByUser)) {
            service.stopSelf()
            return Service.START_NOT_STICKY
        }
        nativeStopRequested = false
        status.value = Status.Starting
        // ★ Перезапуск после убийства системой: Android отдаёт intent == null. Отличать важно —
        // при таком старте нельзя слепо считать, что VPN хочет человек: он мог выключить его
        // раньше. Флаг startedByUser читаем ДО того, как перезапишем его ниже.
        val restartedBySystem = intent == null
        val ticket = startIntent.begin()
        if (kind == SessionStartKind.USER) Settings.startedByUser = true

        if (!receiverRegistered) {
            ContextCompat.registerReceiver(
                service,
                receiver,
                IntentFilter().apply {
                    addAction(Action.SERVICE_CLOSE)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
                    }
                },
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            receiverRegistered = true
        }

        GlobalScope.launch(Dispatchers.IO) {
            serviceMutex.withLock {
            if (!startIntent.current(ticket, Settings.startedByUser)) {
                withContext(Dispatchers.Main) { status.value = Status.Stopped; service.stopSelf() }
                return@withLock
            }
            if (restartedBySystem) {
                if (!Settings.startedByUser) {
                    // VPN был выключен человеком — система просто восстанавливает службу по
                    // инерции. Тихо уходим, не навязываясь.
                    withContext(Dispatchers.Main) {
                        status.value = Status.Stopped
                        service.stopSelf()
                    }
                    return@withLock
                }
                AppEventLog.log("reliability", "startTrigger=STICKY previousCause=UNCONFIRMED")
            }
            AndroidLifecycleDiagnostics.start(kind)
            if (!startIntent.current(ticket, Settings.startedByUser)) {
                AndroidLifecycleDiagnostics.stop(PlannedStop.USER)
                return@withLock
            }
            try {
                startCommandServer()
            } catch (e: Exception) {
                stopAndAlert(Alert.StartCommandServer, startupMessage(e))
                return@withLock
            }
            startService(ticket)
            }
        }
        // ★ START_STICKY, а не NOT_STICKY. Прежде система, убив службу, просто забывала о ней —
        // и VPN оставался выключенным, пока человек не заметит. Журнал 17–18.08: три таких смерти
        // за сутки, простой 717 минут из 1403. Теперь Android поднимет службу сам, а проверка
        // startedByUser выше не даёт воскреснуть тому, что выключили намеренно.
        return Service.START_STICKY
    }

    internal fun onBind(): IBinder = binder

    internal fun onDestroy() {
        if (activeInstance === this) {
            activeInstance = null
            running = false
            ConnectivityWatchdog.stop()
        }
        binder.close()
    }

    internal fun onRevoke() {
        stopService(PlannedStop.REVOKE)
    }

    internal fun sendNotification(notification: Notification) {
        val builder =
            NotificationCompat.Builder(service, notification.identifier).setShowWhen(false)
                .setContentTitle(notification.title).setContentText(notification.body)
                .setOnlyAlertOnce(true).setSmallIcon(R.drawable.ic_menu)
                .setCategory(NotificationCompat.CATEGORY_EVENT)
                .setPriority(NotificationCompat.PRIORITY_HIGH).setAutoCancel(true)
        if (!notification.subtitle.isNullOrBlank()) {
            builder.setContentInfo(notification.subtitle)
        }
        if (!notification.openURL.isNullOrBlank()) {
            builder.setContentIntent(
                PendingIntent.getActivity(
                    service,
                    0,
                    Intent(
                        service,
                        MainActivity::class.java,
                    ).apply {
                        setAction(Action.OPEN_URL).setData(Uri.parse(notification.openURL))
                        setFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                    },
                    ServiceNotification.flags,
                ),
            )
        }
        GlobalScope.launch(Dispatchers.Main) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Application.notification.createNotificationChannel(
                    NotificationChannel(
                        notification.identifier,
                        notification.typeName,
                        NotificationManager.IMPORTANCE_HIGH,
                    ),
                )
            }
            Application.notification.notify(notification.typeID, builder.build())
        }
    }

    /**
     * Убрать уведомление, которое ядро показывало через [sendNotification].
     *
     * Появилось в интерфейсе ядра начиная с sing-box-lx v1.14.0-lx.2x и обязательно к
     * реализации — на нём и споткнулся переход с lx.9 (единственная несовместимость за
     * двадцать выпусков). Отменяем по тому же номеру, под которым показывали: [typeID]
     * передаётся в `notify()` выше, идентификатор канала здесь не нужен и служит лишь
     * для симметрии с вызовом ядра.
     *
     * Канал уведомлений НЕ удаляем: он общий для типа, а не для конкретного сообщения, и
     * его пересоздание сбросило бы пользовательские настройки звука и важности.
     */
    internal fun cancelNotification(identifier: String, typeID: Int) {
        GlobalScope.launch(Dispatchers.Main) {
            runCatching { Application.notification.cancel(typeID) }
        }
    }

    override fun triggerNativeCrash() {
        Thread {
            Thread.sleep(200)
            throw RuntimeException("debug native crash")
        }.start()
    }

    override fun writeDebugMessage(message: String?) {
        Log.d("sing-box", message!!)
    }

    override fun connectSSHAgent(): Int = -1
}
