package io.nekohasekai.sfa.bg

import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.SystemClock
import io.nekohasekai.libbox.InterfaceUpdateListener
import io.nekohasekai.sfa.Application
import io.nekohasekai.sfa.utils.AppEventLog
import java.net.NetworkInterface
import java.util.concurrent.ConcurrentHashMap

object DefaultNetworkMonitor {

    /**
     * Сколько сеть считается плохой после того, как через неё не пошёл трафик.
     *
     * Без этого срока починка не держалась: сторож уводил на мобильную, но `defaultNetwork`
     * оставался прежним, и первый же системный колбэк возвращал нас на тот же мёртвый Wi-Fi.
     * В журнале с устройства 24.07 это видно прямо: в 16:28 ушли на rmnet_data1, а весь
     * остаток сеанса — снова `dial wlan0 (27): no route to host`, сотнями.
     */
    private const val BAD_NETWORK_PENALTY_MS = 3 * 60_000L

    @Volatile
    private var defaultPath = PhysicalNetworkSnapshot<Network, LinkProperties>()
    val defaultNetwork: Network? get() = defaultPath.network
    private var listener: InterfaceUpdateListener? = null
    private var monitoring = false
    @Volatile private var lostDefaultNetwork: Network? = null
    private var callbackGeneration = 0L

    /** Сети, через которые только что не пошёл трафик, и когда мы это заметили. */
    private val badNetworks = ConcurrentHashMap<Network, Long>()
    private val recoveryHold = WatchdogNetworkHold()

    /** Заявка на мобильную сеть — держим, только пока чиним. См. [requestCellularBackup]. */
    @Volatile
    private var cellularRequest: ConnectivityManager.NetworkCallback? = null
    @Volatile
    private var cellularPath = RequestedCellularPath<Network, LinkProperties>()

    /**
     * Дёргается при смене сети (Wi-Fi ↔ мобильная). Ядро при этом переключает только НОВЫЕ
     * соединения, а уже открытые остаются привязаны к исчезнувшему интерфейсу и молча умирают —
     * отсюда «подключено, но трафик не идёт». Сторож использует это, чтобы проверить связь
     * сразу, а не ждать очередной минутной проверки.
     */
    @Volatile
    var onNetworkChanged: ((effectivePathChanged: Boolean) -> Unit)? = null

    suspend fun start() {
        val generation = synchronized(this) {
            monitoring = true
            ++callbackGeneration
            defaultPath = readSnapshot(Application.connectivity.activeNetwork)
            checkDefaultInterfaceUpdate(defaultNetwork)
            callbackGeneration
        }
        DefaultNetworkListener.startSnapshots(this) { snapshot ->
            synchronized(this) {
                if (!monitoring || generation != callbackGeneration) return@startSnapshots
                if (snapshot.network == null) lostDefaultNetwork = defaultNetwork
                else if (snapshot.network == lostDefaultNetwork) lostDefaultNetwork = null
                defaultPath = if (snapshot.network == defaultNetwork && snapshot.link == null)
                    snapshot.copy(link = defaultPath.link) else snapshot
                checkDefaultInterfaceUpdate(snapshot.network)
            }
        }
    }

    suspend fun stop() {
        synchronized(this) {
            monitoring = false
            defaultPath = PhysicalNetworkSnapshot()
            effectivePath = PhysicalNetworkSnapshot()
            lostDefaultNetwork = null
            reportedInterface = null
            reportedIndex = null
            releaseCellularBackup(force = true)
            recoveryHold.reset()
            badNetworks.clear()
        }
        DefaultNetworkListener.stop(this)
    }

    suspend fun require(): Network {
        val network = defaultNetwork
        if (network != null) {
            return network
        }
        return DefaultNetworkListener.get()
    }

    @Synchronized fun setListener(listener: InterfaceUpdateListener?) {
        this.listener = listener
        if (listener != null && monitoring) checkDefaultInterfaceUpdate(defaultNetwork, force = true)
    }

    private fun readSnapshot(network: Network?): PhysicalNetworkSnapshot<Network, LinkProperties> {
        if (network == null || !isAvailable(network)) return PhysicalNetworkSnapshot()
        return readPhysicalSnapshot(network)
    }

    private fun readPhysicalSnapshot(network: Network): PhysicalNetworkSnapshot<Network, LinkProperties> {
        val manager = Application.connectivity
        val caps = manager.getNetworkCapabilities(network) ?: return PhysicalNetworkSnapshot()
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) ||
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return PhysicalNetworkSnapshot()
        return PhysicalNetworkSnapshot(network, manager.getLinkProperties(network),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL))
    }

    /**
     * Сети, через которые в принципе можно выйти наружу: с интернетом и не наши собственные
     * VPN-интерфейсы.
     *
     * Порядок: сначала те, что НЕ в штрафном ящике, внутри — те, что система считает рабочими
     * (validated; именно этой проверкой Android рисует «!» на значке Wi-Fi). Штрафные не
     * выбрасываем совсем — если других нет, лучше плохая сеть, чем никакой.
     *
     * Одного `validated` мало: система снимает этот признак не сразу и может держать его на
     * Wi-Fi, который уже отвечает «no route to host». Поэтому свой вердикт (штрафной ящик)
     * стоит выше системного.
     */
    private fun usableNetworks(): List<Network> {
        val cm = Application.connectivity
        return runCatching {
            cm.allNetworks
                .mapNotNull { network ->
                    val caps = cm.getNetworkCapabilities(network) ?: return@mapNotNull null
                    if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return@mapNotNull null
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return@mapNotNull null
                    if (!isAvailable(network)) return@mapNotNull null
                    Triple(
                        network,
                        !isPenalized(network),
                        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                    )
                }
                .sortedWith(
                    compareByDescending<Triple<Network, Boolean, Boolean>> { it.second }
                        .thenByDescending { it.third },
                )
                .map { it.first }
        }.getOrDefault(emptyList())
    }

    private fun isAvailable(network: Network): Boolean =
        network != lostDefaultNetwork && cellularPath.isAvailable(network)

    /** Сеть в штрафном ящике? Просроченные записи заодно убираем. */
    private fun isPenalized(network: Network): Boolean {
        val since = badNetworks[network] ?: return false
        if (android.os.SystemClock.elapsedRealtime() - since > BAD_NETWORK_PENALTY_MS) {
            badNetworks.remove(network)
            return false
        }
        return true
    }

    /** Забыть все штрафы — связь восстановилась, прошлые вердикты больше не актуальны. */
    fun clearPenalties() = badNetworks.clear()

    /**
     * Есть ли куда уходить — рабочая сеть, отличная от текущей.
     *
     * Сторож спрашивает это, чтобы отличить «телефон вцепился в мёртвый Wi-Fi, а рядом живая
     * мобильная» (чиним) от «интернета нет вообще» (чинить нечем, ждём). Раньше эти два случая
     * не различались, и оба заканчивались бездействием.
     */
    fun hasAlternativeNetwork(): Boolean {
        val current = currentNetwork
        return usableNetworks().any { it != current }
    }

    @Synchronized internal fun recoveryAlternatives(): List<PhysicalNetworkSnapshot<Network, LinkProperties>> {
        val usable = usableNetworks().map(::snapshotFor)
        val current = currentNetwork
        if (!recoveryHold.allowed(SystemClock.elapsedRealtime(), usable.any { it.network == current })) return emptyList()
        return usable.filter { it.network != current && !it.captivePortal && interfaceIndex(it) != null }
            .take(2)
    }

    /** Commit only the freshly probed network, never silently substitute another one. */
    @Synchronized internal fun commitRecoveryNetwork(
        expected: PhysicalNetworkSnapshot<Network, LinkProperties>,
        target: PhysicalNetworkSnapshot<Network, LinkProperties>,
        isCurrent: () -> Boolean,
    ): Boolean {
        val network = target.network ?: return false
        val cb = listener ?: return false
        val index = interfaceIndex(target) ?: return false
        if (!monitoring || effectivePath != expected || network == expected.network || target.captivePortal ||
            snapshotFor(network) != target || readSnapshot(network) != target ||
            !recoveryHold.allowed(SystemClock.elapsedRealtime(), expected.network in usableNetworks()) || !isCurrent()) return false
        reportPath(cb, target, index)
        expected.network?.let { badNetworks[it] = SystemClock.elapsedRealtime() }
        recoveryHold.changed(SystemClock.elapsedRealtime())
        notifyWatchdog(effectivePathChanged = true)
        return true
    }

    /**
     * Попросить систему поднять мобильную сеть.
     *
     * Зачем. Пока телефон подключён к Wi-Fi, Android гасит модем ради батареи, и мобильной
     * сети в списке просто НЕТ. Эта заявка поднимает модем, не трогая выбор системной
     * «главной» сети.
     *
     * Держим заявку только на время сбоя: поднятый модем ест батарею, а трафик через него —
     * мобильные мегабайты. [releaseCellularBackup] зовётся, как только связь вернулась.
     */
    @Synchronized fun requestCellularBackup() {
        if (cellularRequest != null) return
        val callback = object : ConnectivityManager.NetworkCallback() {
            private fun update(transform: (RequestedCellularPath<Network, LinkProperties>) -> RequestedCellularPath<Network, LinkProperties>) {
                DefaultNetworkListener.dispatch {
                    synchronized(DefaultNetworkMonitor) {
                        if (!monitoring || cellularRequest !== this) return@synchronized
                        val previous = cellularPath
                        val next = transform(previous)
                        if (next == previous) return@synchronized
                        cellularPath = next
                        val effective = currentNetwork
                        if (effective != null && next.affectsEffectivePath(effective, previous)) {
                            checkDefaultInterfaceUpdate(defaultNetwork)
                        } else if (next.snapshot.linkState == PhysicalLinkState.Ready &&
                            !next.snapshot.captivePortal && next.snapshot.network != effective) {
                            notifyWatchdog(effectivePathChanged = false)
                        }
                    }
                }
            }

            override fun onAvailable(network: Network) = update {
                val next = it.available(network)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) next else {
                    // Pre-O devices do not guarantee initial link/capability callbacks.
                    val initial = readPhysicalSnapshot(network)
                    if (initial.network == network) next.copy(snapshot = initial) else next
                }
            }
            override fun onLost(network: Network) = update { it.lost(network) }
            override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
                update { it.withLink(network, linkProperties) }
            override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
                val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val captivePortal = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                update { it.withCapabilities(network, validated, captivePortal) }
            }
        }
        cellularRequest = callback
        runCatching {
            Application.connectivity.requestNetwork(
                NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                    .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .build(),
                callback,
            )
        }.onFailure { cellularRequest = null }
    }

    @Synchronized fun releaseCellularBackup(force: Boolean = false) {
        val callback = cellularRequest ?: return
        // A requested mobile path can disappear when its request is released while
        // Android still prefers broken Wi-Fi. Keep it until we leave it or stop VPN.
        val current = currentNetwork
        val cellular = current != null && runCatching {
            Application.connectivity.getNetworkCapabilities(current)
                ?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        }.getOrDefault(false)
        if (WatchdogNetworkHold.retainCellularBackup(cellular, current == defaultNetwork, force)) return
        cellularRequest = null
        cellularPath = RequestedCellularPath()
        runCatching { Application.connectivity.unregisterNetworkCallback(callback) }
    }

    @Synchronized fun releaseCellularBackupAfterConfirmation(expected: Network?, isCurrent: () -> Boolean) {
        if (expected != null && effectivePath.network == expected &&
            effectivePath.linkState == PhysicalLinkState.Ready && isCurrent()) {
            releaseCellularBackup()
        }
    }

    /**
     * Какую сеть отдать ядру.
     *
     * Раньше отдавали ту, что система назначила главной, — и этого хватало ровно до случая,
     * когда телефон держится за мёртвый Wi-Fi: ядро привязывалось к нему, все протоколы разом
     * упирались в «no route to host», а перезагрузка конфига не помогала, потому что отдавали
     * ТУ ЖЕ мёртвую сеть. Теперь выбираем работающую: если главная не проходит проверку
     * системы, а рядом есть живая (обычно мобильная) — уходим на неё автоматически.
     *
     */
    private fun pickNetwork(preferred: Network?): Network? {
        val usable = usableNetworks()
        if (usable.isEmpty()) return preferred?.takeIf(::isAvailable)
        val current = currentNetwork
        if (current != null && current in usable && effectivePath.linkState == PhysicalLinkState.Ready &&
            (!recoveryHold.allowed(SystemClock.elapsedRealtime(), true) ||
                (preferred != current && defaultPath.linkState == PhysicalLinkState.WaitingForLink))) return current

        // Системная «главная» устраивает, только если она реально работает: система не
        // возражает И мы сами не видели через неё отказов (штрафной ящик). Без второй половины
        // проверки любой колбэк возвращал нас на мёртвый Wi-Fi сразу после ухода с него.
        val preferredOk = preferred != null && preferred in usable && !isPenalized(preferred) &&
            defaultPath.validated && !defaultPath.captivePortal
        if (preferredOk) return preferred

        return usable.firstOrNull() ?: preferred
    }

    @Synchronized
    private fun checkDefaultInterfaceUpdate(newNetwork: Network?, force: Boolean = false) {
        val target = snapshotFor(pickNetwork(newNetwork))
        val index = interfaceIndex(target)
        val ready = if (index == null) target.copy(link = null) else target
        val changed = ready != effectivePath || index != reportedIndex
        if (!changed && !force) return
        reportPath(listener, ready, index)
        if (changed) notifyWatchdog(effectivePathChanged = true)
    }

    private fun snapshotFor(network: Network?): PhysicalNetworkSnapshot<Network, LinkProperties> =
        when {
            network == null || !isAvailable(network) -> PhysicalNetworkSnapshot()
            network == defaultPath.network -> defaultPath
            else -> cellularPath.snapshotFor(network) ?: readSnapshot(network)
        }

    private fun interfaceIndex(snapshot: PhysicalNetworkSnapshot<Network, LinkProperties>): Int? {
        val name = snapshot.link?.interfaceName ?: return null
        return runCatching { NetworkInterface.getByName(name)?.index?.takeIf { it > 0 } }.getOrNull()
    }

    private fun reportPath(
        callback: InterfaceUpdateListener?,
        path: PhysicalNetworkSnapshot<Network, LinkProperties>,
        index: Int?,
    ) {
        val name = path.link?.interfaceName
        if (effectivePath.linkState != path.linkState || reportedInterface != name) {
            AppEventLog.log("сеть", "physicalLink=${path.linkState.name}" + if (name != null) " · интерфейс → $name" else "")
        }
        callback?.updateDefaultInterface(name.orEmpty(), index ?: -1, false, false)
        reportedInterface = name
        reportedIndex = index
        effectivePath = path
    }

    private fun notifyWatchdog(effectivePathChanged: Boolean) {
        runCatching { onNetworkChanged?.invoke(effectivePathChanged) }
    }

    /** Имя интерфейса, который сейчас отдан ядру, — для журнала сторожа. */
    @Volatile
    var reportedInterface: String? = null
        private set
    private var reportedIndex: Int? = null

    /**
     * Сеть, которая сейчас реально отдана ядру. Это НЕ всегда [defaultNetwork]: после
     * принудительного ухода на другую сеть системная «главная» остаётся прежней. Штрафовать и
     * сравнивать надо именно эту — иначе штраф уходил бы не на ту сеть, через которую сейчас
     * идёт (точнее, не идёт) трафик.
     */
    @Volatile
    private var effectivePath = PhysicalNetworkSnapshot<Network, LinkProperties>()

    /** The physical network handed to the core can differ from Android's default. */
    internal val currentPath: PhysicalNetworkSnapshot<Network, LinkProperties> get() = effectivePath

    /** A probe can finish before Android delivers the callback for a lost or replaced link. */
    internal fun isLivePath(expected: Network): Boolean {
        val bound = effectivePath
        if (bound.network != expected) return false
        return runCatching { bound.matchesLivePath(readSnapshot(expected)) && effectivePath == bound }
            .getOrDefault(false)
    }

    val currentNetwork: Network? get() = effectivePath.network
    val isWaitingForLink: Boolean get() = effectivePath.linkState == PhysicalLinkState.WaitingForLink
}
