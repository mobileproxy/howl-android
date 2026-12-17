package io.nekohasekai.sfa.bg

import android.net.NetworkCapabilities
import android.os.SystemClock
import io.nekohasekai.libbox.Libbox
import io.nekohasekai.libbox.OutboundGroup
import io.nekohasekai.libbox.StatusMessage
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.R
import io.nekohasekai.sfa.database.Settings
import io.nekohasekai.sfa.connections.LibboxProbeTransport
import io.nekohasekai.sfa.connections.LibboxSelectionTransport
import io.nekohasekai.sfa.connections.SoftSwitching
import io.nekohasekai.sfa.connections.SoftSwitch
import io.nekohasekai.sfa.connections.SwitchOutcome
import io.nekohasekai.sfa.connections.CheckTarget
import io.nekohasekai.sfa.connections.ProbePriority
import io.nekohasekai.sfa.connections.ProbeTransport
import io.nekohasekai.sfa.health.*
import io.nekohasekai.sfa.subscription.NodeSites
import io.nekohasekai.sfa.subscription.ProfileTags
import io.nekohasekai.sfa.utils.AppLifecycleObserver
import io.nekohasekai.sfa.utils.AppEventLog
import io.nekohasekai.sfa.utils.CommandClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.HttpURLConnection
import java.net.Proxy
import java.net.URL
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Checks typed system HTTPS and the explicitly selected exit separately. System DNS can bypass
 * VPN by profile policy; old-flow bytes and cached delay do not prove that a new selected request works.
 * Every decision is scoped to the original service/profile/config/network/manual ticket. Only
 * fresh confirmed reserve requests may softly reroute new flows before a guarded core reload.
 * Application-owned probes share finite admission. Native periodic groups have independent limits.
 */
object ConnectivityWatchdog {

    // Фоновый цикл — это СТРАХОВКА, а не основной способ заметить сбой. Основное — события ниже
    // (экран, передний план, залипание трафика), которые ловят проблему за секунды. Поэтому в
    // норме цикл редкий: будить телефон чаще незачем, когда есть мгновенные сигналы.
    private const val CHECK_INTERVAL_MS = 60_000L
    // Пока идёт сбой, проверяем чаще: минута простоя — это уже «интернет пропал» для человека.
    private const val CHECK_INTERVAL_FAILING_MS = 15_000L
    private const val FIRST_CHECK_DELAY_MS = WatchdogRules.MIN_FIRST_CHECK_MS      // дать туннелю подняться

    // Внеплановые проверки (экран, передний план, залипание) не должны идти лавиной: между ними
    // выдерживаем паузу. Проба и так занимает до ~16с, чаще смысла нет, а поток событий (каждое
    // уведомление зажигает экран) иначе устроил бы шквал проб.
    private const val MIN_TRIGGER_INTERVAL_MS = 8_000L
    // Залипание трафика: приложение ЗАМЕТНО шлёт, а в ответ полная тишина дольше этого срока —
    // верный признак вставшего туннеля. Отдельные простои (ничего не качаем) сюда не попадают:
    // условие требует именно активной отправки без единого ответного байта.
    private const val TRAFFIC_STALL_MS = 9_000L
    private const val TRAFFIC_STALL_UPLINK_BPS = 4_096L  // «шлём», а не фоновый keep-alive
    // Подпись проверки, разбуженной залипанием, — она же в журнале («проверка: …»).
    private const val STALL_TRIGGER = "залипание трафика"

    /**
     * Насколько свежим должен быть встречный трафик, чтобы считать туннель заведомо живым.
     *
     * Двадцать секунд — с запасом больше самой долгой пробы (8 с) и короче интервала проверок,
     * так что «живым» туннель числится только пока байты идут прямо сейчас, а не «шли когда-то».
     */
    private const val TRAFFIC_ALIVE_WINDOW_MS = 20_000L
    private const val PROBE_TIMEOUT_MS = 8_000

    /**
     * Сколько неудачных проверок подряд нужно, чтобы вмешаться. Было 2 — при интервале в 15
     * секунд это давало «полминуты неурядиц — и рвём всё». Стало 3: связь у человека дороже
     * лишних пятнадцати секунд ожидания, а лечение здесь недешёвое — смена узла или
     * переподключение обрывают то, что сейчас качается.
     */
    private const val FAILURES_BEFORE_HEAL = 2
    // Между ступенями лестницы (переподключение → другая сеть → другой сервер) ждём немного:
    // иначе ступени не успевают отработать. Полный откат к длинным паузам — только когда
    // лестница пройдена и ясно, что дело в качестве канала.
    private const val MIN_HEAL_INTERVAL_MS = 30_000L

    // ★ Было 15 минут — и это оказалось второй по величине дырой. По журналу 29.07: 06:49:30 →
    // 07:03:26 сторож 53 раза подряд написал «чинил недавно, жду» и не сделал НИЧЕГО, пока туннель
    // был мёртв. Пауза уместна только когда канал в принципе плох и частые перезапуски лишь рвут
    // то, что ещё проходит; две минуты для этого достаточно. При мёртвом туннеле пауза не
    // применяется вовсе (см. waitBeforeHeal).

    // Как часто подтверждать в журнале, что сторож жив и всё в порядке. Реже — снова появится
    // двусмысленная тишина; чаще — журнал утонет в однотипных строках.
    private const val HEARTBEAT_INTERVAL_MS = 15 * 60_000L
    private const val SETTLE_AFTER_HEAL_MS = 20_000L

    // Цели для проверки САМОЙ сети телефона (мимо туннеля). 1.1.1.1 у части РФ-провайдеров
    // недоступен, поэтому нужен запасной путь — Яндекс-DNS в России доступен практически всегда.
    private val UNDERLYING_PROBE_IPS = listOf("1.1.1.1", "77.88.8.8", "8.8.8.8")

    // Каждая цель со своим коротким таймаутом: три попытки по 8 с подвесили бы проверку на 24 с.
    // All three addresses must fit in the enclosing 8-second deadline.
    private const val UNDERLYING_PROBE_TIMEOUT_MS = 2_500

    private const val PROBE_IP = "1.1.1.1"
    private const val PROBE_PORT = 443


    /**
     * Через сколько после смены сети, запуска или перезапуска ядра заново мерить все узлы.
     *
     * ★ Журнал 15–26.09.2026: строка «замеры» почти всегда была УСТАРЕВШЕЙ. Автоподбор мерит
     * узлы сам только пока им пользуются, а селектор после карусели стоит на конкретном узле —
     * группа засыпает, и замеры обновлялись лишь в моменты смены сети, запуска ядра и смены
     * узла (726 из 819 соседних строк совпадали один в один). Как раз в эти секунды выходы с
     * долгой сессией ещё не готовы: OpenConnect логинится заново («endpoint is not ready yet»),
     * у Hysteria2 переподнимается QUIC. Проба проваливалась — и «—» висел часами. Итог в
     * сводке: OpenConnect 14%, Hysteria2 34%, хотя в работе через Wi-Fi OpenConnect дал 38
     * проверок «в порядке» из 38. Карусель берёт только узлы с числом, так что оба протокола
     * почти никогда не попадали в запасные ходы.
     *
     * Поэтому через полминуты после такого события перемеряем ещё раз, когда сессии уже
     * поднялись, а в спокойное время — вместе с пульсом (см. HEARTBEAT_INTERVAL_MS).
     */
    private const val REMEASURE_DELAY_MS = 30_000L

    // Теги групп НЕ зашиты: «Howl»/«auto» — это имена из нашего sub.php, а у профиля от
    // стороннего сервиса они другие. С зашитыми именами ступень «сменить сервер» на чужом
    // профиле молча ничего не делала: ошибки нет, починки тоже. Читаем их из самого конфига
    // при старте службы — см. ProfileTags.

    private var scope: CoroutineScope? = null
    private var consecutiveFailures = 0

    // Когда последний раз реально прогнали пробы — чтобы будильник и фоновый цикл, сойдясь в одну
    // секунду, не делали двойную работу.
    @Volatile
    private var lastCheckAt = 0L

    // Когда закончилась прошлая проверка и когда запущен сторож — для промежутков из
    // WatchdogRules: «отказы подряд» должны быть разнесены во времени, а не сыпаться пачкой.
    @Volatile
    private var lastCheckEndedAt = 0L

    @Volatile
    private var watchdogStartedAt = 0L

    // ★ Пока ядро перезагружается (профилактика подписки, смена настроек, починка), проверки не
    // идут: туннель в эти секунды не работает по определению, и «сбой» был бы ложным. На Windows
    // 04.10.2026 сторож проверил связь посреди перезапуска ядра и сменил рабочий узел.
    @Volatile
    private var suspendedUntil = 0L

    // «Трафик встал, а узел отвечает» пишем не чаще раза в RARE_LOG_INTERVAL_MS: большая
    // выгрузка будит проверку каждые 8 с, и без ограничения журнал утонул бы в этих строках.
    @Volatile
    private var lastStallOkLogAt = 0L
    private const val RARE_LOG_INTERVAL_MS = 5 * 60_000L

    // Потолок паузы на перезагрузку (если конец почему-то не придёт) и тишина после неё.
    private const val RELOAD_MAX_PAUSE_MS = 60_000L
    private const val SETTLE_AFTER_RELOAD_MS = 10_000L

    // Когда последний раз писали «всё в порядке» — см. HEARTBEAT_INTERVAL_MS.
    @Volatile
    private var lastHeartbeatAt = 0L
    // Сколько мягких починок подряд не восстановили связь: задаёт отступ,
    // но не повышает действие до перезапуска работающего ядра.
    private var healAttempts = 0
    private var networkJob: Job? = null

    // Отложенный повторный замер узлов — см. REMEASURE_DELAY_MS. Новое событие переносит его.
    private var remeasureJob: Job? = null

    // Внеплановые проверки по событиям: время последней (для троттлинга) и подписка на статус
    // ядра, по которой ловим залипание трафика. Volatile — пишутся из потока Command-клиента и
    // сбрасываются из start(): нужна видимость между потоками (гонка сама по себе безвредна —
    // худшее, что бывает, это лишняя проба).
    @Volatile
    private var lastTriggerAt = 0L
    private var statusClient: CommandClient? = null

    @Volatile
    private var trafficStalledSince = 0L

    /**
     * Когда через туннель последний раз шёл ВСТРЕЧНЫЙ трафик — то есть приходили байты.
     *
     * Это самое сильное доказательство, что туннель жив: пробу можно не дождаться по сотне
     * причин, а вот принятые байты подделать нечем. Нужен, чтобы не объявлять сбой во время
     * тяжёлой передачи: канал занят файлом, рукопожатие пробы не укладывается в свои 8 секунд,
     * и сторож раньше делал вывод «туннель мёртв» — рвал соединения и ронял ту самую передачу.
     * Получался порочный круг: чем активнее человек пользуется связью, тем вероятнее сторож её
     * сломает. Журнал 20.08 — 34 разрыва за два часа, файл так и не догрузился.
     */
    @Volatile
    private var lastTrafficAt = 0L

    // Карусель узлов. Автоподбор внутри ядра выбирает узел по короткой пробе и может залипнуть
    // на узле, который на пробу отвечает, но реальный трафик через него у ЭТОГО клиента не идёт
    // (плохой маршрут провайдера — сам узел при этом здоров). Тогда сторож уводит на КОНКРЕТНЫЙ
    // другой узел, а залипший кладёт в штрафной ящик. Подписка на группы даёт список узлов с
    // измеренными задержками и текущий выбор.
    private val groupsLock = Any()
    private var groupsClient: CommandClient? = null
    private var groupsHandler: GroupsHandler? = null
    @Volatile private var groups: WatchdogGroups? = null

    private val selectorSelected get() = groups?.selection
    private val selectorNodes get() = groups?.selector?.nodes.orEmpty()
    private val autoSelected get() = groups?.auto?.selected
    private val autoNodes get() = groups?.auto?.nodes.orEmpty()

    // History belongs to a session/config/network and manual intention, never to the singleton.
    // An old probe may still finish, but can only touch its old state object. Our acknowledged
    // automatic selection keeps this history; profile/reload/network/manual changes replace it.
    private class RecoveryState(val identity: WatchdogIdentity, val revision: Long, var lastHealAt: Long) {
        var recovering = false
        val visitedReserves = mutableSetOf<String>()
        val attemptedReserves = mutableSetOf<String>()
        val unconfirmedReserves = mutableSetOf<String>()

        fun clearReserveProgress() {
            visitedReserves.clear()
            attemptedReserves.clear()
            unconfirmedReserves.clear()
        }
    }
    @Volatile private var recoveryState: RecoveryState? = null

    // One owner applies decisions; repeated alarm/network/presence events coalesce.
    private var checkGate: WatchdogCheckGate? = null
    private val observationGeneration = AtomicLong()
    private var counterIdentity: WatchdogIdentity? = null
    private var lastProbeDiagnosticAt = 0L
    private val preferredReturn = PreferredReturnPolicy()
    private val restartBackoff = WatchdogRestartBackoff()
    private val activeCheck = AtomicReference<Job?>()
    private var routeRecheckJob: Job? = null
    private var activeHealth: Pair<WatchdogObservation, HealthObservation>? = null
    private val systemHttpProbe = SystemHttpProbe()
    private val noHttpFinding = SystemHttpFinding(WatchdogProbeResult.Unavailable, DnsFinding.Unknown, HttpFinding.Unknown)

    private suspend fun currentRouteHttp(): SystemHttpFinding {
        val service = BoxService.activeInstance ?: return noHttpFinding
        if (!service.usesVpn) return systemHttpProbe.run()
        val connectivity = Application.connectivity
        val network = connectivity.activeNetwork ?: return noHttpFinding
        if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true)
            return noHttpFinding
        val findings = coroutineScope {
            ProbeTransport.HEALTH_URLS.map { url ->
                async {
                    SystemHttpProbe(probeRunner,
                        resolve = { network.getByName(it) },
                        open = { network.openConnection(it, Proxy.NO_PROXY) as HttpURLConnection },
                        url = URL(url)).run()
                }
            }.awaitAll()
        }
        if (connectivity.activeNetwork != network) return noHttpFinding
        return findings.bestRouteFinding() ?: noHttpFinding
    }
    private fun now() = SystemClock.elapsedRealtime()

    private fun identity(): WatchdogIdentity {
        val snapshot = groups
        val path = DefaultNetworkMonitor.currentPath
        return WatchdogIdentity(scope ?: this, Settings.selectedProfile, ProfileTags.selector,
            snapshot?.selection, snapshot?.node, observationGeneration.get(),
            path.network, path)
    }

    private fun observationCurrent(observation: WatchdogObservation, ticket: SoftSwitch.Ticket,
        requireLivePath: Boolean = true) =
        scope?.isActive == true && Settings.watchdogEnabled && Settings.startedByUser &&
            SoftSwitching.choices.valid(ticket) && observation.current(identity(), now()) &&
            (!requireLivePath || (observation.identity.network as? android.net.Network)
                ?.let(DefaultNetworkMonitor::isLivePath) != false) &&
            Settings.startedByUser && SoftSwitching.choices.valid(ticket) && observation.current(identity(), now())

    private fun sameSession(observation: WatchdogObservation, ticket: SoftSwitch.Ticket) =
        scope?.isActive == true && Settings.watchdogEnabled && Settings.startedByUser &&
            SoftSwitching.choices.valid(ticket) && observation.sessionCurrent(identity(), now())

    @Synchronized private fun recoveryFor(observation: WatchdogObservation, ticket: SoftSwitch.Ticket): RecoveryState? {
        if (!observationCurrent(observation, ticket)) return null
        val key = observation.identity.copy(selection = null, node = null)
        return recoveryState?.takeIf { it.identity == key && it.revision == ticket.revision }
            ?: RecoveryState(key, ticket.revision, now() - MIN_HEAL_INTERVAL_MS).also { recoveryState = it }
    }

    private fun probeUnavailable(outcome: String, observation: WatchdogObservation) {
        if (now() - lastProbeDiagnosticAt < RARE_LOG_INTERVAL_MS) return
        lastProbeDiagnosticAt = now()
        appendLog("${str(R.string.soft_switch_probe_error)} · check=$outcome · elapsedMs=${now() - observation.startedAt}")
    }
    private val probeRunner = WatchdogProbeRunner()

    fun start() {
        stop()
        if (!Settings.watchdogEnabled) return
        val newScope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        scope = newScope
        consecutiveFailures = 0
        healAttempts = 0
        // The gate keeps the initial 10-second stabilization period. Signals coalesce;
        // moving the throttle into the future would suppress useful checks after startup.
        lastTriggerAt = now() - MIN_TRIGGER_INTERVAL_MS
        lastProbeDiagnosticAt = now() - RARE_LOG_INTERVAL_MS
        lastTrafficAt = 0L
        counterIdentity = null
        trafficStalledSince = 0L
        recoveryState = null
        lastCheckAt = 0L
        lastCheckEndedAt = 0L
        watchdogStartedAt = now()
        suspendedUntil = 0L
        lastStallOkLogAt = 0L
        lastHeartbeatAt = 0L
        // ★ Явно фиксируем перезапуск сторожа и сброс счётчиков. Без этой строки в журнале после
        // «[старт]» просто пропадали сообщения о починке — счётчики обнулены, прошлый сбой уже не
        // «продолжается», и «связь восстановилась» больше не печаталось. Со стороны выглядело как
        // многочасовой обрыв, которого не было.
        appendLog("сторож запущен, счётчики сброшены")
        checkGate = WatchdogCheckGate(newScope, FIRST_CHECK_DELAY_MS,
            { if (hasPendingRecovery()) CHECK_INTERVAL_FAILING_MS else CHECK_INTERVAL_MS }) {
            checkOnce(it, newScope)
        }
        newScope.launch { watchUserPresence() }
        DefaultNetworkMonitor.onNetworkChanged = ::onNetworkChanged
        startTrafficMonitor(newScope)
        startGroupsMonitor(newScope)
        // ★ Будильник — то, что заставляет сторожа работать при спящем экране. Фоновый цикл выше
        // остаётся, но он тикает только пока устройство не спит; на сон полагаемся на будильник.
        WatchdogAlarm.start { onAlarmTick() }
        WatchdogAlarm.schedule(FIRST_CHECK_DELAY_MS)
        // Ядро мерит узлы сразу при запуске, когда OpenConnect ещё не вошёл, — перемеряем.
        scheduleRemeasure()
    }

    /**
     * Сработал будильник (устройство разбужено системой, CPU удержан). Проверяем связь и тут же
     * ставим следующий будильник: интервал зависит от того, идёт ли сейчас сбой.
     */
    private fun onAlarmTick() {
        checkGate?.request("будильник")
        scheduleNextAlarm()
    }

    private fun hasPendingRecovery() = consecutiveFailures > 0 || healAttempts > 0 || restartBackoff.pending()

    private fun scheduleNextAlarm() {
        val failing = hasPendingRecovery()
        WatchdogAlarm.schedule(if (failing) CHECK_INTERVAL_FAILING_MS else CHECK_INTERVAL_MS)
    }

    fun stop() {
        observationGeneration.incrementAndGet()
        activeCheck.getAndSet(null)?.cancel()
        restartBackoff.reset()
        HealthRuntime.stop()
        AndroidLifecycleDiagnostics.invalidate()
        preferredReturn.reset()
        checkGate?.close()
        checkGate = null
        WatchdogAlarm.stop()
        DefaultNetworkMonitor.onNetworkChanged = null
        // Модем поднимали только ради починки — держать его дальше незачем.
        DefaultNetworkMonitor.releaseCellularBackup()
        DefaultNetworkMonitor.clearPenalties()
        statusClient?.let { runCatching { it.disconnect() } }
        statusClient = null
        stopGroupsMonitor()
        recoveryState = null
        networkJob = null
        remeasureJob = null
        routeRecheckJob?.cancel()
        routeRecheckJob = null
        scope?.cancel()
        scope = null
        consecutiveFailures = 0
        healAttempts = 0
    }

    /**
     * Человек взялся за телефон — включил экран или открыл приложение. Скорее всего он вот-вот
     * начнёт пользоваться сетью, поэтому проверяем связь ЗАРАНЕЕ: если что-то отвалилось, пока
     * телефон лежал, к моменту, когда откроют браузер, оно уже будет чиниться, а не «через минуту».
     */
    private suspend fun watchUserPresence() {
        merge(
            AppLifecycleObserver.isScreenOn.filter { it },
            AppLifecycleObserver.isForeground.filter { it },
        ).collect { triggerImmediateCheck("экран/приложение") }
    }

    /**
     * Подписка на статус ядра (те же цифры uplink/downlink, что в уведомлении). Ловит залипание
     * «шлём, а в ответ тишина» за секунды и в фоне — это и есть быстрая реакция без частого
     * опроса. Клиент локальный (в пределах процесса), сеть не трогает.
     */
    private fun startTrafficMonitor(currentScope: CoroutineScope) {
        val client = CommandClient(currentScope, CommandClient.ConnectionType.Status, TrafficHandler, localOnly = true)
        statusClient = client
        runCatching { client.connect() }
    }

    private object TrafficHandler : CommandClient.Handler {
        override fun updateStatus(status: StatusMessage) {
            // Шлём заметно, но в ответ НИ БАЙТА — засекаем, с какого момента длится тишина.
            val sending = status.uplink >= TRAFFIC_STALL_UPLINK_BPS
            val receiving = status.downlink > 0
            // Пришли байты — засекаем момент. Дальше это защитит от ложной тревоги: см.
            // lastTrafficAt и TRAFFIC_ALIVE_WINDOW_MS.
            if (receiving) lastTrafficAt = now()
            if (sending && !receiving) {
                val now = now()
                if (trafficStalledSince == 0L) {
                    trafficStalledSince = now
                } else if (now - trafficStalledSince >= TRAFFIC_STALL_MS) {
                    triggerImmediateCheck(STALL_TRIGGER)
                }
            } else {
                // Пришёл хоть один ответный байт (или перестали слать) — тишины нет.
                trafficStalledSince = 0L
            }
        }
    }

    /**
     * Подписка на группы ядра: список узлов автоподбора с измеренными задержками и текущий выбор.
     * Нужна карусели узлов — чтобы при залипании увести на конкретный рабочий узел, а не
     * переспрашивать автоподбор (он вернёт тот же залипший).
     */
    private fun startGroupsMonitor(owner: CoroutineScope) {
        synchronized(groupsLock) {
            if (scope !== owner || !owner.isActive || groupsClient != null) return
            val handler = GroupsHandler(owner)
            val client = CommandClient(owner, CommandClient.ConnectionType.Groups, handler, localOnly = true)
            groupsHandler = handler
            groupsClient = client
            runCatching { client.connect() }
        }
    }

    private fun stopGroupsMonitor(handler: GroupsHandler? = null) {
        val client = synchronized(groupsLock) {
            if (handler != null && groupsHandler !== handler) return
            groupsHandler = null
            groups = null
            groupsClient.also { groupsClient = null }
        }
        client?.let { runCatching { it.disconnect() } }
    }

    private class GroupsHandler(private val owner: CoroutineScope) : CommandClient.Handler {
        private fun publish(snapshot: WatchdogGroups?) = synchronized(groupsLock) {
            if (groupsHandler !== this || scope !== owner || !owner.isActive) return@synchronized
            val before = groups
            groups = snapshot
            if (before?.selection != snapshot?.selection || before?.node != snapshot?.node ||
                before?.exit != snapshot?.exit ||
                before?.selector?.nodes?.isEmpty() != snapshot?.selector?.nodes?.isEmpty()) {
                HealthRuntime.stop()
                scheduleRouteRecheck()
            }
        }

        override fun onDisconnected() {
            publish(null)
            stopGroupsMonitor(this)
        }

        override fun onConnectionError(kind: CommandClient.ConnectionErrorKind, message: String) {
            if (kind == CommandClient.ConnectionErrorKind.ConnectFailed) onDisconnected()
        }

        override fun updateGroups(newGroups: MutableList<OutboundGroup>) {
            val selectorTag = ProfileTags.selector
            val autoTag = ProfileTags.auto
            fun read(tag: String?): WatchdogGroup? {
                val group = newGroups.firstOrNull { it.tag == tag } ?: return null
                val members = buildMap {
                    val items = group.items
                    while (items.hasNext()) {
                        val item = items.next()
                        put(item.tag, item.urlTestDelay.takeIf {
                            item.tag != autoTag && CheckTarget(item.tag, item.type).checkable
                        })
                    }
                }
                return WatchdogGroup(group.selected.takeIf { it.isNotBlank() }, members)
            }
            publish(WatchdogGroups(selectorTag, autoTag, read(selectorTag), read(autoTag)))
        }
    }

    /** Captured explicit LOCAL intent wins even when the selected tag did not change. */
    fun onManualIntentChanged() {
        observationGeneration.incrementAndGet()
        activeCheck.get()?.cancel()
        restartBackoff.reset()
        recoveryState = null
        counterIdentity = null
        consecutiveFailures = 0
        healAttempts = 0
        preferredReturn.reset()
        HealthRuntime.stop()
        AndroidLifecycleDiagnostics.invalidate()
    }
    fun onManualSelectionAcknowledged() = scheduleRouteRecheck()

    private fun scheduleRouteRecheck() {
        val owner = scope ?: return
        routeRecheckJob?.cancel()
        routeRecheckJob = owner.launch {
            delay(WatchdogRules.MIN_CHECK_SPACING_MS)
            if (scope === owner && Settings.startedByUser && Settings.watchdogEnabled) checkGate?.request("route_changed")
        }
    }

    /** Local setting applies to the running LOCAL service; never to a remote-control target. */
    suspend fun setEnabled(enabled: Boolean) {
        Settings.watchdogEnabled = enabled
        kotlinx.coroutines.withContext(Dispatchers.Main) {
            if (Settings.watchdogEnabled == enabled && BoxService.running) {
                if (enabled) start() else stop()
            }
        }
    }

    /**
     * Внеплановая проверка — не дожидаясь очередного тика цикла. Зовётся по событиям, каждое из
     * которых означает «сейчас человек, скорее всего, упрётся в проблему». Троттлинг обязателен:
     * события идут пачками (уведомления зажигают экран), а проба длится секунды.
     *
     * Ключевое: триггер лишь УСКОРЯЕТ диагностику, но не чинит вслепую — сама починка идёт только
     * если проба реально провалилась. Поэтому ложная тревога безвредна, и сигналы можно держать
     * чувствительными.
     */
    private fun triggerImmediateCheck(trigger: String = "событие") {
        HealthRuntime.refresh()
        val currentScope = scope ?: return
        val now = now()
        if (now - lastTriggerAt < MIN_TRIGGER_INTERVAL_MS) return
        lastTriggerAt = now
        checkGate?.request(trigger)
    }

    /**
     * Смена Wi-Fi ↔ мобильной — самый частый момент, когда соединения умирают незаметно.
     * Ждём, пока сеть устаканится, и проверяем связь сразу, не дожидаясь минутного цикла.
     */
    private fun onNetworkChanged(effectivePathChanged: Boolean) {
        val currentScope = scope ?: return
        if (effectivePathChanged) {
            observationGeneration.incrementAndGet()
            activeCheck.get()?.cancel()
            restartBackoff.networkChanged()
            HealthRuntime.stop()
            AndroidLifecycleDiagnostics.invalidate()
            AndroidLifecycleDiagnostics.physicalNetworkChanged()
            preferredReturn.reset()
            recoveryState = null
        } else if (networkJob?.isActive == true) {
            return
        }
        networkJob?.cancel()
        networkJob = currentScope.launch {
            val changedAt = now()
            delay(WatchdogRules.networkCheckWaitMs(changedAt - watchdogStartedAt, suspendedUntil - changedAt))
            if (effectivePathChanged) {
                appendLog(str(R.string.watchdog_log_network_changed))
                checkGate?.request("смена сети")
            } else {
                checkGate?.request("резервная сеть")
            }
        }
        // Ядро перемерило узлы в момент смены — рано для OpenConnect и Hysteria2. Сети, что
        // сменяются чаще раза в полминуту, перенос отложит замер до последней из них.
        if (effectivePathChanged) scheduleRemeasure()
    }

    private fun scheduleRemeasure() {
        val currentScope = scope ?: return
        remeasureJob?.cancel()
        remeasureJob = currentScope.launch {
            delay(REMEASURE_DELAY_MS)
            remeasure()
        }
    }

    /**
     * Заново мерит все узлы селектора. Выбор узла это не меняет: для селектора ядро только
     * обновляет задержки, которые видят экран «Локации» и карусель.
     */
    private suspend fun remeasure() {
        // Prevention is a coalesced current-path check, never another full native group sweep.
        checkGate?.request("prevention")
    }

    /**
     * Короткая сводка обстановки для журнала: через какой узел идём и по какой сети. Раньше это
     * приходилось восстанавливать по ошибкам ядра, а при разборе журнала именно этих двух фактов
     * не хватало, чтобы понять «узел плохой» или «сеть плохая».
     */
    fun diagnosticNode(): String? = selectorSelected?.takeIf { it != ProfileTags.auto } ?: autoSelected

    private fun context(trigger: String): String {
        val net = DefaultNetworkMonitor.reportedInterface
        return "сеть ${net ?: "?"} · проверка: $trigger"
    }

    /**
     * Ядро начинает перезагрузку (BoxService.serviceReload0): проверки на паузу. Память сторожа
     * из старой конфигурации не переносим — новый профиль может использовать те же теги узлов.
     */
    fun pauseForReload(watchdog: Boolean = false) {
        observationGeneration.incrementAndGet()
        stopGroupsMonitor()
        if (!watchdog) {
            activeCheck.get()?.cancel()
            restartBackoff.reset()
        }
        HealthRuntime.stop()
        AndroidLifecycleDiagnostics.invalidate()
        preferredReturn.reset()
        recoveryState = null
        suspendedUntil = now() + RELOAD_MAX_PAUSE_MS
    }

    /** Перезагрузка закончилась: ещё немного тишины, пока поднимаются соединения. */
    fun resumeAfterReload(watchdog: Boolean = false) {
        observationGeneration.incrementAndGet()
        HealthRuntime.stop()
        AndroidLifecycleDiagnostics.invalidate()
        preferredReturn.reset()
        recoveryState = null
        suspendedUntil = now() + SETTLE_AFTER_RELOAD_MS
        val owner = scope ?: return
        startGroupsMonitor(owner)
        owner.launch {
            delay(SETTLE_AFTER_RELOAD_MS)
            if (owner === scope) checkGate?.request(if (watchdog) "core_recovery" else "core_reloaded")
        }
    }

    private suspend fun checkOnce(trigger: String, owner: CoroutineScope) {
        if (scope !== owner) return
        val startedAt = now()
        if (startedAt < suspendedUntil) return
        val ticket = SoftSwitching.choices.automatic() ?: return
        val observedIdentity = identity()
        if (counterIdentity != observedIdentity) {
            consecutiveFailures = 0
            healAttempts = 0
            lastCheckAt = 0
            lastCheckEndedAt = 0
            counterIdentity = observedIdentity
        }
        if (WatchdogRules.skipCheck(startedAt - watchdogStartedAt, startedAt - lastCheckAt,
                startedAt - lastCheckEndedAt, consecutiveFailures > 0 || healAttempts > 0)) return
        lastCheckAt = startedAt
        val observation = WatchdogObservation(observedIdentity, startedAt)
        val health = HealthRuntime.monitor.begin(HealthContext(observedIdentity.owner, observedIdentity.profile,
            observedIdentity.generation, observedIdentity.selector, observedIdentity.node, observedIdentity.network, ticket.revision))
        activeHealth = observation to health
        try {
            val completed = supervisorScope {
                val check = async(start = CoroutineStart.LAZY) {
                    withTimeoutOrNull(WatchdogObservation.DEADLINE_MS) { checkBody(trigger, observation, ticket); true }
                }
                activeCheck.set(check)
                try { check.await() }
                catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    true
                } finally { activeCheck.compareAndSet(check, null) }
            }
            if (completed == null && scope === owner && owner.isActive && Settings.startedByUser &&
                SoftSwitching.choices.valid(ticket) && observation.belongsToSession(identity()))
                probeUnavailable("deadline", observation)
        } catch (e: CancellationException) { throw e }
        catch (_: WatchdogProbeUnavailableException) {
            if (sameSession(observation, ticket)) probeUnavailable("unavailable", observation)
        } finally {
            if (scope === owner) {
                lastCheckEndedAt = now()
                if (owner.isActive && Settings.startedByUser && SoftSwitching.choices.valid(ticket) && observedIdentity == identity()) {
                    HealthRuntime.refresh()
                    val snapshot = HealthRuntime.view()
                    if (snapshot.context == health.context && snapshot.assessment.state == HealthState.CheckUnavailable)
                        AndroidLifecycleDiagnostics.observation(health, snapshot)
                }
                scheduleNextAlarm()
            }
        }
    }

    private suspend fun checkBody(trigger: String, observation: WatchdogObservation, ticket: SoftSwitch.Ticket) {
        if (DefaultNetworkMonitor.isWaitingForLink) {
            publishHealth(observation, ticket, HealthEvidence(selected = ProbeFinding.Unavailable), requireLivePath = false)
            return
        }
        val recovery = recoveryFor(observation, ticket) ?: return
        // Нет сети вообще (самолётный режим, нет сигнала) — не наша беда, чинить нечего.
        if (DefaultNetworkMonitor.currentNetwork == null) {
            consecutiveFailures = 0
            publishHealth(observation, ticket, HealthEvidence(hasNetwork = false))
            preferredReturn.reset()
            return
        }

        val protocol = NodeSites.current[observation.identity.node]?.proto
        val openConnect = protocol.equals("openconnect", ignoreCase = true)
        val state = underlyingNetwork()
        val coreReady = BoxService.activeInstance?.watchdogCoreReady()
        if (coreReady == true) restartBackoff.coreReady()
        if (coreReady == false) {
            if (state == UnderlyingNetwork.CAPTIVE_PORTAL) {
                publishHealth(observation, ticket, HealthEvidence(captiveHint = true))
                return
            }
            if (!restartBackoff.scheduleIfIdle(now(), stoppedCore = true)) {
                publishHealth(observation, ticket, HealthEvidence(selected = ProbeFinding.Unavailable))
                return
            }
            markRecovering(observation, ticket)
            if (restartBackoff.due(now()) &&
                probeRunner.run(PROBE_TIMEOUT_MS.toLong()) { underlyingReachable(it) } == WatchdogProbeResult.Reachable)
                restartCore(observation, ticket, requireStopped = true)
            return
        }
        if (coreReady == true && groups == null && observationCurrent(observation, ticket))
            scope?.let(::startGroupsMonitor)
        val snapshot = groups?.takeIf {
            it.selectorTag == observation.identity.selector && it.selection == observation.identity.selection &&
                it.node == observation.identity.node
        }
        if (snapshot?.exit == SelectedExit.Missing) {
            recoverMissingExit(observation, ticket, recovery, snapshot, coreReady, state)
            return
        }
        val vpnTarget = snapshot?.exit == SelectedExit.Checkable
        val preference = observation.identity.selector?.let { SelectionPreferenceRuntime.store.read(observation.identity.profile, it) }
        val preferredLeaf = preference?.target?.let { target ->
            if (target == ProfileTags.auto) autoSelected?.takeIf { leaf -> autoNodes.any { it.first == leaf } }
            else target.takeIf { value -> selectorNodes.any { it.first == value } }
        }
        val monitorPreferred = preferredLeaf != null && preference?.target != observation.identity.selection
        data class Findings(val tunnel: WatchdogProbeResult, val system: SystemHttpFinding,
            val selected: WatchdogProbeResult, val preferred: WatchdogProbeResult?, val physical: WatchdogProbeResult?)
        val findings = coroutineScope {
            val tunnel = async { probeRunner.run(PROBE_TIMEOUT_MS.toLong()) { tcpReachable(it) } }
            val system = async { currentRouteHttp() }
            val selected = async {
                if (vpnTarget && observation.identity.node != null)
                    WatchdogSelectedPathProbe(LibboxProbeTransport.createLocal(ProbePriority.Active, ProbeTransport.HEALTH_URLS)).confirm(observation.identity.node)
                else WatchdogProbeResult.Unavailable
            }
            val preferred = async {
                if (monitorPreferred) WatchdogSelectedPathProbe(LibboxProbeTransport.createLocal(ProbePriority.Background, ProbeTransport.HEALTH_URLS)).confirm(preferredLeaf!!)
                else null
            }
            val physical = async {
                if (monitorPreferred && state == UnderlyingNetwork.OK) probeRunner.run(PROBE_TIMEOUT_MS.toLong()) { underlyingReachable(it) }
                else null
            }
            Findings(tunnel.await(), system.await(), selected.await(), preferred.await(), physical.await())
        }
        if (!observationCurrent(observation, ticket)) return
        val tunnelResult = findings.tunnel
        val domainResult = findings.system.outcome
        val vpnHttpRequired = BoxService.activeInstance?.usesVpn == true
        val selectedResult = routeResult(findings.selected, findings.system)
        val selectedPathFailed = vpnTarget && findings.selected == WatchdogProbeResult.NoResponse
        var physicalResult = findings.physical
        if (selectedPathFailed && state != UnderlyingNetwork.CAPTIVE_PORTAL && physicalResult == null)
            physicalResult = probeRunner.run(PROBE_TIMEOUT_MS.toLong()) { underlyingReachable(it) }
        if (!observationCurrent(observation, ticket)) return
        if (groups?.exit != snapshot?.exit) return
        fun WatchdogProbeResult?.finding() = when (this) {
            WatchdogProbeResult.Reachable -> ProbeFinding.Responded
            WatchdogProbeResult.NoResponse -> ProbeFinding.Failed
            WatchdogProbeResult.Unavailable -> ProbeFinding.Unavailable
            null -> ProbeFinding.NotChecked
        }
        val trafficAlive = lastTrafficAt > 0 && now() - lastTrafficAt in 0 until TRAFFIC_ALIVE_WINDOW_MS
        val probeEvidence = "selectedProbe=${findings.selected} routeHttps=$domainResult " +
            "physicalProbe=${physicalResult ?: "NotChecked"} tlsProbe=$tunnelResult " +
            "systemDns=${findings.system.dns} systemHttp=${findings.system.http}"
        publishHealth(observation, ticket, HealthEvidence(captiveHint = state == UnderlyingNetwork.CAPTIVE_PORTAL,
            selected = findings.selected.finding(), physical = physicalResult.finding(), systemDns = findings.system.dns,
            systemHttp = findings.system.http, tls = tunnelResult.finding(), oldTraffic = trafficAlive,
            vpnTarget = vpnTarget, vpnHttpRequired = vpnHttpRequired))
        if (monitorPreferred && preference != null && selectedResult == WatchdogProbeResult.Reachable) {
            maybeReturnPreferred(observation, ticket, preference, preferredLeaf!!, findings.preferred, physicalResult)
            if (!observationCurrent(observation, ticket)) return
        } else preferredReturn.reset()
        if (!vpnTarget || findings.selected == WatchdogProbeResult.Unavailable) {
            probeUnavailable("selected-unavailable", observation)
            return
        }
        val domainOk = domainResult == WatchdogProbeResult.Reachable
        if (vpnHttpRequired && ((!selectedPathFailed && !domainOk) ||
                (selectedPathFailed && domainOk && physicalResult != WatchdogProbeResult.Reachable))) {
            // The checks disagree. Keep the current route and require a fresh failure streak.
            consecutiveFailures = 0
            recovery.recovering = false
            probeUnavailable("partial $probeEvidence", observation)
            return
        }
        val allowCoreRestart = !vpnHttpRequired || domainResult == WatchdogProbeResult.NoResponse
        if (openConnect && findings.selected == WatchdogProbeResult.NoResponse && state == UnderlyingNetwork.OK) {
            if (recoverEarly(observation, ticket, protocol, findings.selected, physicalResult ?: WatchdogProbeResult.Unavailable,
                    restrictedNetwork = false, allowCoreRestart = allowCoreRestart)) return
        }
        if (selectedPathFailed && physicalResult == WatchdogProbeResult.Unavailable) {
            probeUnavailable("physical-unavailable", observation)
            return
        }

        // Fresh response through the selected exit is distinct from bypass DNS and old flows.
        // Old traffic may continue while NEW requests fail; do not let it hide that failure.
        if (selectedResult == WatchdogProbeResult.Reachable) {
            if (!observationCurrent(observation, ticket)) return
            // Проверку разбудило «залипание», а связь в порядке — так выглядит большая выгрузка:
            // наружу идут байты, а обратно только подтверждения TCP, которых счётчик ядра не
            // видит. Отмечаем в журнале (редко), чтобы при разборе было видно, почему сторож
            // ничего не тронул.
            if (trigger == STALL_TRIGGER) {
                val now = now()
                if (now - lastStallOkLogAt >= RARE_LOG_INTERVAL_MS) {
                    lastStallOkLogAt = now
                    appendLog(str(R.string.watchdog_log_stall_node_ok))
                }
            }
            // ★ «Пульс»: раз в HEARTBEAT_INTERVAL_MS подтверждаем, что сторож жив и всё в порядке.
            // Без него УСПЕШНЫЕ проверки в журнал не попадали, и тишина читалась двояко: то ли
            // связь была в порядке, то ли сторож вообще не работал (телефон спал). При разборе
            // журнала 31.07–02.08 это дало фантомные «обрывы» на 194 и 491 минуту, которых на
            // деле не было. Раз в 15 минут — 4 строки в час, журнал не раздувают.
            val now = now()
            if (now - lastHeartbeatAt >= HEARTBEAT_INTERVAL_MS) {
                lastHeartbeatAt = now
                // В режиме локального прокси ответ выхода подтверждает его доступность,
                // а отдельная системная проверка может остаться неподтверждённой.
                val why = if (domainOk) "" else " · system_check=unconfirmed selected_exit=responding"
                appendLog("selected_exit=responding · ${context(trigger)}$why")
                // ★ Замеры пишем ВМЕСТЕ С ПУЛЬСОМ, а не только при переключении. Иначе видно
                // исключительно аварийную картину: за 16–17.08 строк с замерами набралось 14 штук,
                // все — из моментов сбоя. По ним нельзя понять, как автоподбор выбирает в норме и
                // какие протоколы вообще доходят до замера. Раз в 15 минут одна строка — дёшево.
                measurementsLine()?.let { appendLog(it) }
                // И тут же перемеряем: следующий пульс запишет замеры не старше 15 минут, а не
                // застывшие с последней смены сети. В своей корутине — проба длится секунды,
                // а проверку держит мьютекс.
                scope?.launch { remeasure() }
            }
            // Связь есть — значит парк не при чём: обнуляем счётчик кругов и разрешаем снова
            // сообщить о переходе в редкий режим, если авария повторится.
            recovery.recovering = false
            recovery.clearReserveProgress()
            restartBackoff.reset()
            DefaultNetworkMonitor.releaseCellularBackupAfterConfirmation(observation.identity.network as? android.net.Network) {
                observationCurrent(observation, ticket)
            }
            if (consecutiveFailures > 0 || healAttempts > 0) {
                appendLog(str(R.string.health_available))
            }
            consecutiveFailures = 0
            healAttempts = 0
            return
        }

        consecutiveFailures++
        // Обстановка в начале каждого сбоя — отдельной строкой, чтобы не переписывать
        // локализованные сообщения ниже: сразу видно узел, сеть и чем вызвана проверка.
        if (consecutiveFailures == 1) {
            appendLog("сбой · ${context(trigger)} · $probeEvidence")
        }
        // Выбранный выход не ответил. Тип следующего действия зависит от физической пробы.
        val what = str(R.string.soft_switch_no_response)

        // ★ Выясняем, ЧЬЯ это беда. Перезапуск лечит только зависший туннель; если у самого
        // телефона нет рабочего интернета, перезапуск бесполезен и вреден — он рвёт и те
        // соединения, что ещё проходят.
        if (!observationCurrent(observation, ticket)) return

        // Каптивный Wi-Fi ждёт, пока человек войдёт на страницу гостевой сети. Тут мы бессильны.
        if (state == UnderlyingNetwork.CAPTIVE_PORTAL) {
            appendLog(str(R.string.watchdog_log_captive))
            return
        }

        // ★★ Сеть телефона мертва. РАНЬШЕ ЗДЕСЬ БЫЛ ВЫХОД — и это была главная дыра: лестница
        // починки никогда не доходила до смены сети ровно в том случае, ради которого её и
        // делали. Журнал ядра 24.07: сотни `dial wlan0 (27): no route to host` подряд с 17:20
        // до 18:03, смены сети так и не случилось, помогло только ручное переподключение.
        // ★ Вердикт системы обновляется редко и врёт. Журнал 29.07, окно 06:50–07:04: Wi-Fi
        // числился валидным, а прямые соединения через wlan0 отваливались по таймауту — сторож
        // считал сеть телефона исправной и потому уходил в долгую паузу вместо смены сети.
        // Поэтому при мёртвом туннеле дополнительно проверяем САМУ сеть телефона, минуя туннель.
        // Android validation is a hint, not a completed failed request. No network blame without a fresh physical probe.
        val networkDead = physicalResult == WatchdogProbeResult.NoResponse
        if (!observationCurrent(observation, ticket)) return
        if (networkDead) {
            // Пока телефон держится за Wi-Fi, Android гасит модем — и уходить физически некуда.
            // Просим систему поднять мобильную заранее: к следующей проверке она уже поднимется.
            DefaultNetworkMonitor.requestCellularBackup()
            if (!DefaultNetworkMonitor.hasAlternativeNetwork()) {
                // Альтернативы нет — это честное «интернета нет», а не наша беда. Счётчик НЕ
                // сбрасываем: проверки останутся частыми и подхватят сеть, как только она будет.
                AppEventLog.log("сторож", str(R.string.health_no_internet_hint), repeatScope = observation.identity)
                return
            }
        }

        // Мёртвая сеть — приговор окончательный, второе мнение не нужно: чиним сразу.
        if (consecutiveFailures < FAILURES_BEFORE_HEAL && !networkDead && !recovery.recovering) {
            appendLog(str(R.string.watchdog_log_recheck, what))
            return
        }

        if (networkDead && now() - recovery.lastHealAt < MIN_HEAL_INTERVAL_MS) {
            appendLog(str(R.string.watchdog_log_wait, what))
            return
        }

        markRecovering(observation, ticket)
        recovery.lastHealAt = now()
        recovery.recovering = true
        consecutiveFailures = 0

        // Network probe failure is not evidence that every application flow is
        // dead. Keep the running core/TUN; only replace the route of NEW flows.
        if (networkDead) {
            if (observationCurrent(observation, ticket)) switchPhoneNetwork(what) { observationCurrent(observation, ticket) }
        } else {
            appendLog(str(R.string.watchdog_log_switch_server, what))
            recoverServers(observation, ticket, allowCoreRestart)
        }
        if (sameSession(observation, ticket) && recovery.recovering) {
            healAttempts++
            counterIdentity = identity()
            if (networkDead) suspendedUntil = now() + SETTLE_AFTER_HEAL_MS
        }
    }

    private fun publishHealth(observation: WatchdogObservation, ticket: SoftSwitch.Ticket, evidence: HealthEvidence,
        requireLivePath: Boolean = true): Boolean {
        if (!observationCurrent(observation, ticket, requireLivePath)) return false
        val health = activeHealth?.takeIf { it.first === observation }?.second ?: return false
        if (!HealthRuntime.monitor.observe(health, evidence)) return false
        val preference = observation.identity.selector?.let { SelectionPreferenceRuntime.store.read(observation.identity.profile, it) }
        HealthRuntime.monitor.setTemporaryFallback(preference != null && preference.target != observation.identity.selection)
        AndroidLifecycleDiagnostics.observation(health, HealthRuntime.view())
        return true
    }

    private fun markRecovering(observation: WatchdogObservation, ticket: SoftSwitch.Ticket) {
        if (!observationCurrent(observation, ticket)) return
        activeHealth?.takeIf { it.first === observation }?.second?.let { health ->
            if (HealthRuntime.monitor.recovering(health)) AndroidLifecycleDiagnostics.observation(health, HealthRuntime.view(), attempted = true)
        }
    }

    /** Stability is fresh samples, not elapsed time since the emergency switch. */
    private suspend fun maybeReturnPreferred(observation: WatchdogObservation, ticket: SoftSwitch.Ticket,
        preference: SelectionPreference, preferredLeaf: String, preferred: WatchdogProbeResult?, physical: WatchdogProbeResult?) {
        val id = observation.identity
        fun current() = observationCurrent(observation, ticket) &&
            SelectionPreferenceRuntime.store.read(id.profile, preference.selector) == preference &&
            (if (preference.target == ProfileTags.auto) autoSelected == preferredLeaf && autoNodes.any { it.first == preferredLeaf }
             else selectorNodes.any { it.first == preference.target })
        fun WatchdogProbeResult?.finding() = when (this) {
            WatchdogProbeResult.Reachable -> PreferredReturnFinding.Success
            WatchdogProbeResult.NoResponse -> PreferredReturnFinding.Failed
            WatchdogProbeResult.Unavailable -> PreferredReturnFinding.Unavailable
            null -> PreferredReturnFinding.Missing
        }
        val checkedAt = now()
        val decision = preferredReturn.observe(PreferredReturnContext(id.owner, id.owner, id.profile, preference.selector,
            id.generation, id.network, ticket.revision, preference.revision, preference.target,
            eligiblePreferred = true, active = Settings.startedByUser),
            PreferredReturnObservation(preferred.finding(), physical.finding(), checkedAt, checkedAt, current()), checkedAt)
        if (!decision.eligible || !current()) return
        val selector = id.selector ?: return
        val expected = id.selection ?: return
        val previousLeaf = id.node ?: return
        val result = selectAndVerify(observation, ticket, preference.target, 0, preferredLeaf, eligible = {
            SelectionPreferenceRuntime.store.read(id.profile, selector) == preference
        })
        preferredReturn.reset()
        val actual = identity()
        if (result != WatchdogProbeResult.Reachable && actual.selection == preference.target && sameSession(observation, ticket)) {
            selectAndVerify(WatchdogObservation(actual, observation.startedAt), ticket, expected, 0, previousLeaf, rollback = true)
        }
    }

    private suspend fun recoverMissingExit(observation: WatchdogObservation, ticket: SoftSwitch.Ticket,
        recovery: RecoveryState, snapshot: WatchdogGroups, coreReady: Boolean?, state: UnderlyingNetwork) {
        consecutiveFailures = 0
        recovery.recovering = false
        if (!publishHealth(observation, ticket, HealthEvidence(captiveHint = state == UnderlyingNetwork.CAPTIVE_PORTAL,
                selected = ProbeFinding.Unavailable, vpnTarget = false))) return
        if (!snapshot.canSearchMissingExit(coreReady, state == UnderlyingNetwork.CAPTIVE_PORTAL, NodeSites.current.keys) ||
            now() - recovery.lastHealAt < MIN_HEAL_INTERVAL_MS) return
        if (probeRunner.run(PROBE_TIMEOUT_MS.toLong()) { underlyingReachable(it) } != WatchdogProbeResult.Reachable ||
            !observationCurrent(observation, ticket) || groups?.exit != SelectedExit.Missing) return

        recovery.lastHealAt = now()
        appendLog("routeRecovery=SELECTED_EXIT_MISSING")
        // A missing route alone is not evidence that a running core should be restarted.
        recoverServers(observation, ticket, allowCoreRestart = false, missingExit = true)
    }

    /** Two fresh failures through the selected endpoint cannot be masked by old-flow traffic. */
    private suspend fun recoverEarly(observation: WatchdogObservation, ticket: SoftSwitch.Ticket,
        protocol: String?, selected: WatchdogProbeResult, physical: WatchdogProbeResult, restrictedNetwork: Boolean,
        allowCoreRestart: Boolean): Boolean {
        if (!WatchdogRecoveryPolicy.canProbeReserveEarly(protocol, selected, physical, restrictedNetwork,
                now() - watchdogStartedAt, observationCurrent(observation, ticket))) return false
        val recovery = recoveryFor(observation, ticket) ?: return false
        markRecovering(observation, ticket)
        recovery.lastHealAt = now()
        recovery.recovering = true
        appendLog(str(R.string.watchdog_log_switch_server, str(R.string.soft_switch_no_response)))
        recoverServers(observation, ticket, allowCoreRestart)
        if (sameSession(observation, ticket) && recovery.recovering) {
            healAttempts++
            consecutiveFailures = 0
            counterIdentity = identity()
        }
        return true
    }

    /** Строки журнала берём из ресурсов: журнал видит пользователь, а языков у приложения пять. */
    private fun str(id: Int, vararg args: Any): String =
        runCatching { Application.application.getString(id, *args) }.getOrDefault("")

    /** Ступень «уйти на другую сеть телефона» — вынесена, т.к. зовётся из двух веток лестницы. */
    private suspend fun switchPhoneNetwork(what: String, current: () -> Boolean) {
        val previous = DefaultNetworkMonitor.currentPath
        DefaultNetworkMonitor.requestCellularBackup()
        val alternatives = DefaultNetworkMonitor.recoveryAlternatives()
        if (alternatives.isEmpty()) {
            appendLog("networkRecovery=WAIT_COOLDOWN_OR_PATH")
            return
        }
        val alternative = probePhysicalAlternatives(alternatives, current) { candidate ->
            probeRunner.run(PROBE_TIMEOUT_MS.toLong()) { underlyingReachable(it, candidate.network) }
        }
        if (!current()) return
        if (alternative == null) {
            appendLog("networkRecovery=NO_CONFIRMED_ALTERNATE count=${alternatives.size}")
            return
        }
        if (!DefaultNetworkMonitor.commitRecoveryNetwork(previous, alternative, current)) return
        val via = DefaultNetworkMonitor.reportedInterface
        appendLog(
            if (via != null) str(R.string.watchdog_log_switch_network_via, what, via)
            else str(R.string.watchdog_log_switch_network, what),
        )
    }

    private fun routeResult(selected: WatchdogProbeResult, http: SystemHttpFinding): WatchdogProbeResult =
        if (BoxService.activeInstance?.usesVpn == true) combineRouteProbes(selected, http.outcome) else selected

    /** An acknowledged selector command only changes the destination of new flows. */
    private suspend fun selectAndVerify(observation: WatchdogObservation, ticket: SoftSwitch.Ticket,
        target: String, delayMs: Int, expectedLeaf: String = target, eligible: () -> Boolean = { true },
        rollback: Boolean = false, allowUnselected: Boolean = false): WatchdogProbeResult {
        val selector = observation.identity.selector ?: return WatchdogProbeResult.Unavailable
        val from = observation.identity.selection
        if (from == null && !allowUnselected) return WatchdogProbeResult.Unavailable
        val choices = SoftSwitching.choices
        val command = LibboxSelectionTransport.create(null)
        val result = choices.select(ticket, target, from, { selectorSelected },
            stillCurrent = { sameSession(observation, ticket) && eligible() },
            probe = { delayMs }, commit = {
                command.select(selector, target) { observationCurrent(observation, ticket) && eligible() }
            })
        if (result != SwitchOutcome.Switched || !sameSession(observation, ticket))
            return WatchdogProbeResult.Unavailable
        synchronized(groupsLock) {
            val snapshot = groups ?: return WatchdogProbeResult.Unavailable
            val group = snapshot.selector ?: return WatchdogProbeResult.Unavailable
            if (!sameSession(observation, ticket) || snapshot.selectorTag != selector ||
                (group.selected != from && group.selected != target) || target !in group.members)
                return WatchdogProbeResult.Unavailable
            groups = snapshot.copy(selector = group.copy(selected = target))
        }
        val expected = observation.identity.copy(selection = target, node = expectedLeaf)
        if (identity() != expected) return WatchdogProbeResult.Unavailable
        val confirmation = WatchdogObservation(expected, observation.startedAt)
        val (native, http) = coroutineScope {
            val selected = async {
                WatchdogSelectedPathProbe(LibboxProbeTransport.createLocal(ProbePriority.Active, ProbeTransport.HEALTH_URLS))
                    .confirm(selector)
            }
            val routed = async { currentRouteHttp() }
            selected.await() to routed.await()
        }
        if (!observationCurrent(confirmation, ticket) || groups?.exit != SelectedExit.Checkable)
            return WatchdogProbeResult.Unavailable
        val verified = routeResult(native, http)
        val health = HealthRuntime.monitor.begin(HealthContext(expected.owner, expected.profile, expected.generation,
            expected.selector, expected.node, expected.network, ticket.revision))
        activeHealth = confirmation to health
        if (verified == WatchdogProbeResult.Reachable) {
            if (!publishHealth(confirmation, ticket, HealthEvidence(selected = ProbeFinding.Responded, systemDns = http.dns,
                    systemHttp = http.http, vpnHttpRequired = BoxService.activeInstance?.usesVpn == true)))
                return WatchdogProbeResult.Unavailable
            restartBackoff.reset()
            DefaultNetworkMonitor.releaseCellularBackupAfterConfirmation(expected.network as? android.net.Network) {
                observationCurrent(confirmation, ticket)
            }
            recoveryFor(confirmation, ticket)?.let {
                it.recovering = false
                it.clearReserveProgress()
            }
            consecutiveFailures = 0
            healAttempts = 0
            counterIdentity = expected
        } else {
            val preference = SelectionPreferenceRuntime.store.read(expected.profile, selector)
            HealthRuntime.monitor.setTemporaryFallback(preference != null && preference.target != target)
            markRecovering(confirmation, ticket)
        }
        appendLog("routeConfirmation=$verified rollback=$rollback elapsedMs=${now() - observation.startedAt} " +
            "selectedProbe=$native routeHttps=${http.outcome} systemDns=${http.dns} systemHttp=${http.http}")
        return verified
    }

    private suspend fun restartCore(observation: WatchdogObservation, ticket: SoftSwitch.Ticket, requireStopped: Boolean = false) {
        BoxService.activeInstance?.recoverCore(ticket, requireStopped, { observationCurrent(observation, ticket) }) {
            restartBackoff.started()
            appendLog("coreRecovery=START")
        }
    }

    private suspend fun recoverServers(observation: WatchdogObservation, ticket: SoftSwitch.Ticket,
        allowCoreRestart: Boolean, missingExit: Boolean = false) {
        val recovery = recoveryFor(observation, ticket) ?: return
        if (allowCoreRestart && restartBackoff.pendingForLiveRoute()) {
            if (restartBackoff.due(now())) restartCore(observation, ticket)
            return
        }
        if (!restartBackoff.maySearch(now())) return
        val probe = LibboxProbeTransport.createLocal(ProbePriority.Recovery, ProbeTransport.HEALTH_URLS)
        val id = observation.identity
        val selector = id.selector ?: return
        val initial = id.node
        val sites = NodeSites.current
        val preference = SelectionPreferenceRuntime.store.read(id.profile, selector)?.target
        val preferredNode = preference?.takeIf { it != ProfileTags.auto && it in sites } ?: initial
        // Profiles in this branch have no stable city ID. A structured location label is the fallback.
        val city = preferredNode?.let(NodeSites::label)?.takeIf { it.isNotEmpty() }
        val preferredProtocol = preferredNode?.let(sites::get)?.proto
        val eligible = selectorNodes.filter { (missingExit || it.first != initial) && it.first != id.selection && it.first in sites }
        val sameCity = eligible.map { it.first }.filter { tag ->
            city != null && preferredProtocol != null && NodeSites.label(tag) == city && sites[tag]?.proto != preferredProtocol
        }.toSet()
        var expectedRoute = id
        fun currentRoute() = observationCurrent(WatchdogObservation(expectedRoute, observation.startedAt), ticket) &&
            (!missingExit || expectedRoute != id || groups?.exit == SelectedExit.Missing)
        val order = WatchdogRules.order(eligible, sites, listOfNotNull(initial))
            .filterNot { it in recovery.visitedReserves }.sortedBy { it in recovery.attemptedReserves }
        val untouched = order.filterNot { it in recovery.unconfirmedReserves }
        val skippedUnconfirmed = untouched.isNotEmpty() && untouched.size != order.size
        if (untouched.isEmpty()) recovery.unconfirmedReserves.clear()
        val search = searchWatchdogReserves(if (skippedUnconfirmed) untouched else order, sameCity,
            current = ::currentRoute,
            measure = { group, preferred ->
                recovery.attemptedReserves.addAll(group)
                probeReserveBatch(group, 9400, preferred = preferred, completed = { result ->
                    if (result.completed && result.delay == null && currentRoute()) recovery.visitedReserves.add(result.tag)
                }) { probe.measure(it, 2) }.also { results ->
                    AppEventLog.log("сторож",
                        "reserveBatch scheduled=${group.size} completed=${results.count { it.completed }} alive=${results.count { it.delay != null }}",
                        repeatScope = observation.identity)
                }
            },
            apply = { candidate ->
                val result = selectAndVerify(WatchdogObservation(expectedRoute, observation.startedAt), ticket,
                    candidate.tag, candidate.delay!!, eligible = {
                        selectorNodes.any { it.first == candidate.tag } &&
                            (!missingExit || selectorSelected == candidate.tag || currentRoute())
                    }, allowUnselected = missingExit)
                val applied = expectedRoute.copy(selection = candidate.tag, node = candidate.tag)
                if (identity() == applied && sameSession(observation, ticket)) expectedRoute = applied
                else if (result == WatchdogProbeResult.Unavailable && currentRoute())
                    recovery.unconfirmedReserves.add(candidate.tag)
                result
            },
            consumed = { recovery.visitedReserves.add(it) }, batchSize = 12)
        if (currentRoute() && search in setOf(ReserveSearchOutcome.Deadline, ReserveSearchOutcome.Exhausted, ReserveSearchOutcome.Unavailable)) {
            if (search != ReserveSearchOutcome.Deadline) recovery.clearReserveProgress()
            if (allowCoreRestart && search == ReserveSearchOutcome.Exhausted && !skippedUnconfirmed)
                restartBackoff.exhausted(now())
            appendLog("reserveSearch=$search restartPending=${restartBackoff.pending()}")
        }
    }

    private fun measurementsLine(): String? {
        val pool = (autoNodes + selectorNodes).distinctBy { it.first }
        if (pool.isEmpty()) return null
        val measured = pool.map { it.second }.filter { it > 0 }
        return "замеры: ${measured.size}/${pool.size} · bestMs=${measured.minOrNull() ?: "?"}"
    }

    private enum class UnderlyingNetwork { OK, NO_INTERNET, CAPTIVE_PORTAL }

    /**
     * Что думает о нижележащей сети сама система. Android постоянно проверяет каждую сеть на
     * реальный выход в интернет — это тот самый механизм, который рисует «!» на значке Wi-Fi
     * и предлагает войти в гостевую сеть. Переиспользуем его вердикт вместо своих догадок.
     *
     * Сеть здесь физическая (Wi-Fi/мобильная), а не наш tun: DefaultNetworkListener специально
     * запрашивает не-VPN сеть. При сомнениях считаем, что сеть в порядке, — лучше лишний раз
     * попробовать починить, чем молча ничего не делать.
     */
    private fun underlyingNetwork(): UnderlyingNetwork {
        val network = DefaultNetworkMonitor.currentNetwork ?: return UnderlyingNetwork.OK
        val caps = runCatching {
            Application.connectivity.getNetworkCapabilities(network)
        }.getOrNull() ?: return UnderlyingNetwork.OK
        return when {
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) ->
                UnderlyingNetwork.CAPTIVE_PORTAL

            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ->
                UnderlyingNetwork.NO_INTERNET

            else -> UnderlyingNetwork.OK
        }
    }

    /**
     * Работает ли САМА сеть телефона, минуя туннель. Сокет создаём фабрикой конкретной сети
     * (`Network.socketFactory`) — тогда пакет уходит через физический интерфейс, а не в tun.
     *
     * Зачем, если есть вердикт системы: он обновляется редко и запаздывает. По журналу 29.07
     * Android держал Wi-Fi «валидным», пока прямые соединения через wlan0 отваливались по
     * таймауту. Своя проба отвечает на вопрос «а сеть-то живая прямо сейчас» и включает ступень
     * «уйти на мобильную» тогда, когда она и нужна.
     */
    private fun underlyingReachable(resources: WatchdogProbeResources, target: android.net.Network? = DefaultNetworkMonitor.currentNetwork): Boolean {
        val network = target ?: return false
        // ★ Несколько целей, а не одна. Проверять только 1.1.1.1 нельзя: в РФ его у многих
        // провайдеров режут, и «сеть телефона мертва» получалось на живой сети — сторож писал
        // «нет интернета, перезапуск не поможет» и НЕ ЧИНИЛ (в журнале 30.07 — 14 раз против 3
        // до правки). Считаем сеть мёртвой, только если недоступны ВСЕ, включая российский DNS.
        for (host in UNDERLYING_PROBE_IPS) {
            val ok = try {
                resources.own(network.socketFactory.createSocket()).use { socket ->
                    if (BoxService.activeInstance?.protectRecoverySocket(socket) != true)
                        throw WatchdogProbeUnavailableException()
                    socket.connect(
                        InetSocketAddress(InetAddress.getByName(host), PROBE_PORT),
                        UNDERLYING_PROBE_TIMEOUT_MS,
                    )
                    socket.isConnected
                }
            } catch (_: java.io.IOException) { false }
            if (ok) return true
        }
        return false
    }

    /**
     * Туннель без DNS: соединение до литерального адреса И настоящий обмен пакетами с той стороной.
     *
     * ★ Одного connect() мало. В режиме tun рукопожатие подтверждает САМ sing-box внутри телефона,
     * ещё до того как выяснится, что наружу не ушло ничего. Проба возвращала «туннель жив» на
     * узле, который не пропускал вообще ни байта, — и лестница лечения сворачивала на мягкую
     * ветку «шалит DNS» вместо смены сервера (журнал 06.08: семь часов «DNS не отвечает (туннель
     * жив)» на мёртвом узле). Поэтому доводим до TLS-рукопожатия: оно требует ответа удалённой
     * стороны, локально его подделать нечем.
     */
    private fun tcpReachable(resources: WatchdogProbeResources): Boolean = resources.own(Socket()).use { socket ->
        socket.connect(InetSocketAddress(InetAddress.getByName(PROBE_IP), PROBE_PORT), PROBE_TIMEOUT_MS)
        socket.soTimeout = PROBE_TIMEOUT_MS
        // autoClose = false: внешний use() и так закроет сокет, двойное закрытие ни к чему.
        val ssl = resources.own((SSLSocketFactory.getDefault() as SSLSocketFactory)
            .createSocket(socket, PROBE_IP, PROBE_PORT, false) as SSLSocket)
        ssl.use {
            it.startHandshake()
            true
        }
    }

    private fun appendLog(message: String) {
        AppEventLog.log("сторож", message)
    }
}
