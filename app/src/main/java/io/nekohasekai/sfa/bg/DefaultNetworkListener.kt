/*******************************************************************************
 *                                                                             *
 *  Copyright (C) 2019 by Max Lv <max.c.lv@gmail.com>                          *
 *  Copyright (C) 2019 by Mygod Studio <contact-shadowsocks-android@mygod.be>  *
 *                                                                             *
 *  This program is free software: you can redistribute it and/or modify       *
 *  it under the terms of the GNU General Public License as published by       *
 *  the Free Software Foundation, either version 3 of the License, or          *
 *  (at your option) any later version.                                        *
 *                                                                             *
 *  This program is distributed in the hope that it will be useful,            *
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of             *
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the              *
 *  GNU General Public License for more details.                               *
 *                                                                             *
 *  You should have received a copy of the GNU General Public License          *
 *  along with this program. If not, see <http://www.gnu.org/licenses/>.       *
 *                                                                             *
 *******************************************************************************/

package io.nekohasekai.sfa.bg

import android.annotation.TargetApi
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import io.nekohasekai.sfa.Application
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.ObsoleteCoroutinesApi
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.actor
import kotlinx.coroutines.runBlocking

object DefaultNetworkListener {
    private sealed class NetworkMessage {
        class Start(
            val key: Any,
            val listener: (PhysicalNetworkSnapshot<Network, LinkProperties>) -> Unit,
        ) : NetworkMessage()

        class Get : NetworkMessage() {
            val response = CompletableDeferred<Network>()
        }

        class Stop(val key: Any) : NetworkMessage()
        class Put(val network: Network) : NetworkMessage()
        class Capabilities(val network: Network, val validated: Boolean, val captivePortal: Boolean) : NetworkMessage()
        class Link(val network: Network, val link: LinkProperties) : NetworkMessage()
        class Lost(val network: Network) : NetworkMessage()
        class Run(val action: () -> Unit) : NetworkMessage()
    }

    @OptIn(DelicateCoroutinesApi::class, ObsoleteCoroutinesApi::class)
    private val networkActor =
        GlobalScope.actor<NetworkMessage>(Dispatchers.IO, capacity = Channel.UNLIMITED) {
            val listeners = mutableMapOf<Any, (PhysicalNetworkSnapshot<Network, LinkProperties>) -> Unit>()
            var snapshot = PhysicalNetworkSnapshot<Network, LinkProperties>()
            val pendingRequests = arrayListOf<NetworkMessage.Get>()
            fun update(next: PhysicalNetworkSnapshot<Network, LinkProperties>) {
                if (snapshot == next) return
                snapshot = next
                listeners.values.forEach { it(next) }
            }
            for (message in channel) {
                when (message) {
                    is NetworkMessage.Start -> {
                        if (listeners.isEmpty()) register()
                        listeners[message.key] = message.listener
                        if (snapshot.network != null) message.listener(snapshot)
                    }

                    is NetworkMessage.Get -> when {
                        listeners.isEmpty() ->
                            message.response.completeExceptionally(IllegalStateException("Missing network listener"))
                        snapshot.network == null -> pendingRequests += message
                        else -> snapshot.network?.let { message.response.complete(it) }
                    }

                    is NetworkMessage.Stop -> {
                        if (listeners.remove(message.key) != null && listeners.isEmpty()) {
                            snapshot = PhysicalNetworkSnapshot()
                            pendingRequests.forEach { it.response.cancel() }
                            pendingRequests.clear()
                            unregister()
                        }
                    }

                    is NetworkMessage.Put -> {
                        if (listeners.isEmpty()) continue
                        pendingRequests.forEach { it.response.complete(message.network) }
                        pendingRequests.clear()
                        var next = snapshot.available(message.network)
                        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
                            // API 24/25 do not guarantee initial link/capability callbacks.
                            val manager = Application.connectivity
                            next = next.withLink(message.network, manager.getLinkProperties(message.network))
                            manager.getNetworkCapabilities(message.network)?.let {
                                next = next.withCapabilities(message.network,
                                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
                                    it.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL))
                            }
                        }
                        update(next)
                    }

                    is NetworkMessage.Capabilities ->
                        update(snapshot.withCapabilities(message.network, message.validated, message.captivePortal))
                    is NetworkMessage.Link -> update(snapshot.withLink(message.network, message.link))
                    is NetworkMessage.Lost -> update(snapshot.lost(message.network))
                    is NetworkMessage.Run -> message.action()
                }
            }
        }

    suspend fun start(key: Any, listener: (Network?) -> Unit) {
        var previous: Network? = null
        startSnapshots(key) { snapshot ->
            if (previous != snapshot.network) {
                previous = snapshot.network
                listener(snapshot.network)
            }
        }
    }

    internal suspend fun startSnapshots(
        key: Any,
        listener: (PhysicalNetworkSnapshot<Network, LinkProperties>) -> Unit,
    ) = networkActor.send(NetworkMessage.Start(key, listener))

    suspend fun get(): Network = if (fallback) {
        @TargetApi(23)
        Application.connectivity.activeNetwork
            ?: error("missing default network") // failed to listen, return current if available
    } else {
        NetworkMessage.Get().run {
            networkActor.send(this)
            response.await()
        }
    }

    suspend fun stop(key: Any) = networkActor.send(NetworkMessage.Stop(key))

    internal fun dispatch(action: () -> Unit) {
        networkActor.trySend(NetworkMessage.Run(action))
    }

    // NB: this runs in ConnectivityThread, and this behavior cannot be changed until API 26
    private object Callback : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = runBlocking {
            networkActor.send(
                NetworkMessage.Put(
                    network,
                ),
            )
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            val validated = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val captivePortal = networkCapabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            runBlocking { networkActor.send(NetworkMessage.Capabilities(network, validated, captivePortal)) }
        }

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) = runBlocking {
            networkActor.send(NetworkMessage.Link(network, linkProperties))
        }

        override fun onLost(network: Network) = runBlocking {
            networkActor.send(
                NetworkMessage.Lost(
                    network,
                ),
            )
        }
    }

    @Volatile private var fallback = false
    private val request =
        NetworkRequest.Builder().apply {
            addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            addCapability(NetworkCapabilities.NET_CAPABILITY_NOT_RESTRICTED)
            if (Build.VERSION.SDK_INT == 23) { // workarounds for OEM bugs
                removeCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                removeCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
            }
        }.build()
    /**
     * Колбэки сети приходят СЮДА, а не в главный поток.
     *
     * Обработчик синхронно ходит в system_server за свойствами сети и дёргает ядро, а при
     * переключении сервера таких событий прилетает пачка. На главном потоке это подвешивает
     * интерфейс: экраны перестают открываться, потом всё появляется разом.
     */
    private val callbackHandler = Handler(
        HandlerThread("howl-network-callback").apply { start() }.looper,
    )

    /**
     * Unfortunately registerDefaultNetworkCallback is going to return VPN interface since Android P DP1:
     * https://android.googlesource.com/platform/frameworks/base/+/dda156ab0c5d66ad82bdcf76cda07cbc0a9c8a2e
     *
     * This makes doing a requestNetwork with REQUEST necessary so that we don't get ALL possible networks that
     * satisfies default network capabilities but only THE default network. Unfortunately, we need to have
     * android.permission.CHANGE_NETWORK_STATE to be able to call requestNetwork.
     *
     * Source: https://android.googlesource.com/platform/frameworks/base/+/2df4c7d/services/core/java/com/android/server/ConnectivityService.java#887
     */
    private fun register() {
        when (Build.VERSION.SDK_INT) {
            in 31..Int.MAX_VALUE ->
                @TargetApi(31)
                {
                    Application.connectivity.registerBestMatchingNetworkCallback(
                        request,
                        Callback,
                        callbackHandler,
                    )
                }

            in 28 until 31 ->
                @TargetApi(28)
                { // we want REQUEST here instead of LISTEN
                    Application.connectivity.requestNetwork(request, Callback, callbackHandler)
                }

            in 26 until 28 ->
                @TargetApi(26)
                {
                    Application.connectivity.registerDefaultNetworkCallback(Callback, callbackHandler)
                }

            in 24 until 26 ->
                @TargetApi(24)
                {
                    Application.connectivity.registerDefaultNetworkCallback(Callback)
                }

            else ->
                try {
                    fallback = false
                    Application.connectivity.requestNetwork(request, Callback)
                } catch (e: RuntimeException) {
                    fallback =
                        true // known bug on API 23: https://stackoverflow.com/a/33509180/2245107
                }
        }
    }

    private fun unregister() {
        runCatching {
            Application.connectivity.unregisterNetworkCallback(Callback)
        }
    }
}
