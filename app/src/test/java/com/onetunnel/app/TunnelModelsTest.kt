package com.onetunnel.app

import com.onetunnel.app.model.AuthType
import com.onetunnel.app.model.PerAppMode
import com.onetunnel.app.model.ThemeMode
import com.onetunnel.app.model.TunnelMode
import com.onetunnel.app.model.TunnelProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TunnelModelsTest {

    @Test
    fun `tunnel modes resolve wire names and defaults`() {
        assertEquals(TunnelMode.SSH_TLS, TunnelMode.fromWireName("ssh_tls"))
        assertEquals(TunnelMode.SSH_PROXY_SNI, TunnelMode.fromWireName("ssh_proxy_sni"))
        assertEquals(TunnelMode.SSH_SNI_SPOOF, TunnelMode.fromWireName("ssh_sni_spoof"))
        assertEquals(TunnelMode.SSH_WS, TunnelMode.fromWireName("ssh_ws"))
        assertEquals(TunnelMode.SSH_WSS, TunnelMode.fromWireName("ssh_wss"))
        assertEquals(TunnelMode.SSH_CF_WS, TunnelMode.fromWireName("ssh_cf_ws"))
        assertEquals(TunnelMode.SSH_TLS, TunnelMode.fromWireName("unknown"))
    }

    @Test
    fun `enum parsers and endpoint summary format accurately`() {
        assertEquals(AuthType.PRIVATE_KEY, AuthType.fromWireName("private_key"))
        assertEquals(PerAppMode.INCLUDE, PerAppMode.fromWireName("include"))
        assertEquals(ThemeMode.LIGHT_CLASSIC, ThemeMode.fromWireName("light_classic"))

        val proxyProfile = TunnelProfile(
            mode = TunnelMode.SSH_PROXY_SNI,
            host = "ssh.example.com",
            port = 22,
            proxyHost = "10.0.0.1",
            proxyPort = 8080
        )
        assertEquals("ssh.example.com:22 via 10.0.0.1:8080", proxyProfile.endpointSummary())

        val cfProfile = TunnelProfile(
            mode = TunnelMode.SSH_CF_WS,
            host = "104.16.1.1",
            port = 443,
            sni = "cdn.example.com"
        )
        assertTrue(cfProfile.endpointSummary().contains("SNI: cdn.example.com"))
    }
}
