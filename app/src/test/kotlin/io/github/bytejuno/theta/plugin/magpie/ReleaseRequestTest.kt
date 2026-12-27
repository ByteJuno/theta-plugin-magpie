package io.github.bytejuno.theta.plugin.magpie

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Test

class ReleaseRequestTest {
    @Test fun githubAcceptHeaderIsSentBeforeConnectingOnBothHops() {
        val seen = CopyOnWriteArrayList<String>()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            seen.add(exchange.requestHeaders.getFirst("Accept").orEmpty())
            if (exchange.requestURI.path == "/latest") {
                exchange.responseHeaders.add("Location", "/release")
                exchange.sendResponseHeaders(302, -1)
            } else {
                exchange.sendResponseHeaders(200, 2)
                exchange.responseBody.use { it.write("{}".toByteArray()) }
            }
            exchange.close()
        }
        server.start()
        try {
            assertEquals("{}", MagpieReleaseClient.httpGetText("http://127.0.0.1:${server.address.port}/latest"))
            assertEquals(List(2) { "application/vnd.github+json" }, seen)
        } finally {
            server.stop(0)
        }
    }
}
