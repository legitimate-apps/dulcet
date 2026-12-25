package com.legitimateapps.dulcet

import android.app.Application
import com.legitimateapps.dulcet.search.conformance.DownloadRelaunchResumeScenario
import com.legitimateapps.dulcet.search.conformance.HostCredentialCipher
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The phone app's downloads survive a dropped connection and a relaunch without starting over (spec
 * §14.5). [DownloadRelaunchResumeScenario] drives the production registry, WorkManager task and
 * worker in the phone app's own runtime; only the server and the Keystore are stand-ins.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, shadows = [HostCredentialCipher::class],
    instrumentedPackages = ["com.legitimateapps.dulcet"])
class DownloadRelaunchResumeTest {
    private val scenario = DownloadRelaunchResumeScenario()

    @Before fun setUp() {
        val context = org.robolectric.RuntimeEnvironment.getApplication()
        val connectivity = context.getSystemService(android.net.ConnectivityManager::class.java)
        val shadow = org.robolectric.Shadows.shadowOf(connectivity)
        @Suppress("DEPRECATION")
        shadow.setActiveNetworkInfo(org.robolectric.shadows.ShadowNetworkInfo.newInstance(
            android.net.NetworkInfo.DetailedState.CONNECTED, android.net.ConnectivityManager.TYPE_WIFI, 0, true, android.net.NetworkInfo.State.CONNECTED))
        val wifi = org.robolectric.shadows.ShadowNetworkCapabilities.newInstance()
        org.robolectric.Shadows.shadowOf(wifi).addTransportType(android.net.NetworkCapabilities.TRANSPORT_WIFI)
        org.robolectric.Shadows.shadowOf(wifi).addCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        shadow.setNetworkCapabilities(connectivity.activeNetwork, wifi)
        scenario.setUp()
    }
    @After fun tearDown() = scenario.tearDown()

    @Test fun aPartialFileKeptAfterADroppedConnectionIsResumedWithARangeRequestAfterARelaunch() = scenario.run()
}
