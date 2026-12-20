package com.darsh.autoswitch

import org.junit.Assert.assertEquals
import org.junit.Test

class WifiNameTest {
    @Test
    fun readsCmdWifiStatus() {
        val out = """
            Wifi is enabled
            Wifi scanning is always available
            ==== Primary ClientModeManager instance ====
            Wifi is connected to "Home WiFi 5G"
            WifiInfo: SSID: "Home WiFi 5G", BSSID: 02:00:00:00:00:00, MAC: 02:00:00:00:00:00, IP: /192.168.1.20
        """.trimIndent()
        assertEquals(listOf("Home WiFi 5G"), WifiHelper.parseShellStatus(out))
    }

    @Test
    fun notConnected() {
        val out = "Wifi is enabled\n==== Primary ClientModeManager instance ====\nWifi is not connected"
        assertEquals(emptyList<String>(), WifiHelper.parseShellStatus(out))
    }

    @Test
    fun nameWithQuotesAndSpaces() {
        assertEquals(listOf("Flat 4's \"fast\" net"), WifiHelper.parseShellStatus("Wifi is connected to \"Flat 4's \"fast\" net\""))
    }

    @Test
    fun dumpsysFallback() {
        val out = "mWifiInfo SSID: \"Cafe\", BSSID: aa:bb:cc:dd:ee:ff, MAC: 02:00:00:00:00:00"
        assertEquals(listOf("Cafe"), WifiHelper.parseShellStatus(out))
    }
}
