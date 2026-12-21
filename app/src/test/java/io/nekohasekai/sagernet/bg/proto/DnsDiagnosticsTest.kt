package app.qthrone.mobile.bg.proto

import app.qthrone.mobile.outbound.config.GeneratorSettings
import org.junit.Assert.*
import org.junit.Test
import app.qthrone.mobile.outbound.config.DnsServers

class DnsDiagnosticsTest {
    @Test fun xrayPreservesCustomResolversAndPorts() {
        for ((address, transport) in listOf(
            "udp://private.example:5353" to "tcp",
            "quic://private.example:5353" to "tls",
            "udp://1.1.1.1:5353" to "tcp"
        )) {
            val original = DnsServers.remote(address, false)
            val actual = DnsServers.remote(address, true)
            assertEquals(transport, actual.string("type"))
            assertEquals(original.string("server"), actual.string("server"))
            assertEquals(5353, actual.int("server_port"))
            assertEquals(address.substringBefore(":"), original.string("type"))
        }
        assertEquals("tcp", DnsServers.remote("192.0.2.1", true).string("type"))
        assertEquals("https", DnsServers.remote("1.1.1.1", true).string("type"))
        assertEquals("/custom", DnsServers.remote("https://private.example/custom", true).string("path"))
    }

    @Test fun customTransportChangeRedactsHost() {
        val config = """{"dns":{"servers":[{"type":"tls","tag":"dns-remote","server":"private.example"}]}}"""
        assertEquals("Remote DNS transport changed: quic/custom -> tls/custom",
            DnsDiagnostics.remoteChange(config, "quic://private.example"))
    }

    @Test fun effectiveDnsLabelsDoNotExposeResolverSecrets() {
        val settings=GeneratorSettings(directDns="https://secret-user:secret-pass@private.example/secret-path?token=secret-token",
            remoteDns="https://8.8.8.8/dns-query")
        assertEquals("Effective DNS: source=subscription; direct=https/custom; remote=https/google; underlying=system",
            DnsDiagnostics.summary(settings,true))
        assertEquals("system",DnsDiagnostics.describe("localhost"))
        assertEquals("udp/cloudflare",DnsDiagnostics.describe("1.1.1.1"))
    }
}
