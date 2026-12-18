package com.muse.app

import android.app.Application
import android.net.ConnectivityManager
import android.net.Network
import java.net.Socket
import java.net.SocketException
import javax.net.SocketFactory
import okhttp3.Dns
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowNetwork

@RunWith(RobolectricTestRunner::class)
@Config(
    sdk = [33],
    application = Application::class,
    shadows = [AndroidHttpTest.ActiveNetwork::class, AndroidHttpTest.RestrictedNetwork::class],
)
class AndroidHttpTest {
    @Implements(ConnectivityManager::class)
    class ActiveNetwork {
        @Implementation fun getActiveNetwork(): Network = ShadowNetwork.newInstance(187)
    }

    @Implements(Network::class)
    class RestrictedNetwork : ShadowNetwork() {
        @Implementation override fun bindSocket(socket: Socket) {
            throw SocketException("Binding socket to network 187 failed: EPERM (Operation not permitted)")
        }
    }

    @Test fun connectsWithoutExplicitNetworkBinding() {
        val app = RuntimeEnvironment.getApplication()
        val network = requireNotNull(app.getSystemService(ConnectivityManager::class.java).activeNetwork)
        assertThrows(SocketException::class.java) { network.socketFactory.createSocket().close() }

        val http = AndroidHttp.client()
        http.socketFactory.createSocket().close()
        assertSame(SocketFactory.getDefault(), http.socketFactory)
        assertSame(Dns.SYSTEM, http.dns)
    }
}
