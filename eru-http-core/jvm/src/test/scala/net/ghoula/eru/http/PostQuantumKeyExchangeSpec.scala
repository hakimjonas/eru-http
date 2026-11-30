package net.ghoula.eru.http

import munit.FunSuite

import java.net.InetSocketAddress
import java.nio.channels.{ServerSocketChannel, SocketChannel}
import java.nio.file.Files

/** Verifies that TLS 1.3 hybrid post-quantum key exchange (X25519MLKEM768) is available and used.
  *
  * The JDK does not expose the group that was negotiated on an SSLEngine, so the handshake tests
  * restrict both ends to a single group: a completed handshake under that restriction is the proof
  * that the group was used. Requires JDK 25.0.5 or later (JDK-8314323, which implements JEP 527).
  */
class PostQuantumKeyExchangeSpec extends FunSuite {

  private val hybridGroup = "X25519MLKEM768"
  private val classicalGroup = "x25519"
  private val runtimeRequirement = "requires JDK 25.0.5 or later (JDK-8314323)"

  test("default TLS 1.3 engine offers X25519MLKEM768") {
    requireHybridKeyExchange()
  }

  test("TLS 1.3 handshake completes with X25519MLKEM768 pinned on both ends") {
    requireHybridKeyExchange()
    val (keyStorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val serverSocket = ServerSocketChannel.open()
      serverSocket.bind(new InetSocketAddress("localhost", 0)): Unit
      val port = serverSocket.socket().getLocalPort

      val serverConfig = TlsConfig(
        protocols = List(TlsVersion.TLSv1_3),
        keyStorePath = Some(keyStorePath.toString),
        keyStorePassword = Some(password),
        namedGroups = Some(List(hybridGroup))
      )
      val clientConfig = TlsConfig.tls13Only.copy(trustAll = true, namedGroups = Some(List(hybridGroup)))
      val serverContext = SSLContextFactory.createServerContext(serverConfig)
      val clientContext = SSLContextFactory.createClientContext(clientConfig)

      @volatile var serverProtocol = ""
      @volatile var serverError: Option[Throwable] = None

      val serverThread = new Thread(() => {
        try {
          val clientSocket = serverSocket.accept()
          val serverSsl = SSLSocketChannel.server(
            clientSocket,
            serverContext,
            SSLSocketChannel.Http2Protocols,
            protocols = serverConfig.protocols,
            namedGroups = serverConfig.namedGroups
          )
          serverSsl.readTimeoutMillis = 10000
          serverSsl.doHandshake()
          serverProtocol = serverSsl.getApplicationProtocol
          serverSsl.close()
        } catch {
          case error: Throwable => serverError = Some(error)
        }
      })
      serverThread.start()

      val clientSocket = SocketChannel.open(new InetSocketAddress("localhost", port))
      val clientSsl = SSLSocketChannel.client(
        clientSocket,
        clientContext,
        "localhost",
        port,
        verifyHostname = false,
        alpnProtocols = SSLSocketChannel.Http2Protocols,
        protocols = clientConfig.protocols,
        namedGroups = clientConfig.namedGroups
      )

      try {
        clientSsl.readTimeoutMillis = 10000
        clientSsl.doHandshake()
        val clientProtocol = clientSsl.getApplicationProtocol

        serverThread.join(15000)
        serverError.foreach(error => throw error)
        assertEquals(clientProtocol, "h2", "Client should negotiate h2 over the hybrid group")
        assertEquals(serverProtocol, "h2", "Server should negotiate h2 over the hybrid group")
      } finally {
        clientSsl.close()
        serverSocket.close()
        serverThread.join(15000)
      }
    } finally {
      Files.deleteIfExists(keyStorePath): Unit
    }
  }

  test("classical-only client still connects to a server on JVM defaults") {
    val (keyStorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val serverSocket = ServerSocketChannel.open()
      serverSocket.bind(new InetSocketAddress("localhost", 0)): Unit
      val port = serverSocket.socket().getLocalPort

      val serverConfig = TlsConfig(
        protocols = List(TlsVersion.TLSv1_3),
        keyStorePath = Some(keyStorePath.toString),
        keyStorePassword = Some(password)
      )
      val clientConfig = TlsConfig.tls13Only.copy(trustAll = true, namedGroups = Some(List(classicalGroup)))
      val serverContext = SSLContextFactory.createServerContext(serverConfig)
      val clientContext = SSLContextFactory.createClientContext(clientConfig)

      @volatile var serverProtocol = ""
      @volatile var serverError: Option[Throwable] = None

      val serverThread = new Thread(() => {
        try {
          val clientSocket = serverSocket.accept()
          val serverSsl = SSLSocketChannel.server(
            clientSocket,
            serverContext,
            SSLSocketChannel.Http2Protocols,
            protocols = serverConfig.protocols,
            namedGroups = serverConfig.namedGroups
          )
          serverSsl.readTimeoutMillis = 10000
          serverSsl.doHandshake()
          serverProtocol = serverSsl.getApplicationProtocol
          serverSsl.close()
        } catch {
          case error: Throwable => serverError = Some(error)
        }
      })
      serverThread.start()

      val clientSocket = SocketChannel.open(new InetSocketAddress("localhost", port))
      val clientSsl = SSLSocketChannel.client(
        clientSocket,
        clientContext,
        "localhost",
        port,
        verifyHostname = false,
        alpnProtocols = SSLSocketChannel.Http2Protocols,
        protocols = clientConfig.protocols,
        namedGroups = clientConfig.namedGroups
      )

      try {
        clientSsl.readTimeoutMillis = 10000
        clientSsl.doHandshake()
        val clientProtocol = clientSsl.getApplicationProtocol

        serverThread.join(15000)
        serverError.foreach(error => throw error)
        assertEquals(clientProtocol, "h2", "Classical-only client should complete the handshake and negotiate h2")
        assertEquals(serverProtocol, "h2", "Server should complete the handshake and negotiate h2")
      } finally {
        clientSsl.close()
        serverSocket.close()
        serverThread.join(15000)
      }
    } finally {
      Files.deleteIfExists(keyStorePath): Unit
    }
  }

  test("unknown named group is rejected at connection setup") {
    val config = TlsConfig.tls13Only.copy(namedGroups = Some(List("NoSuchGroup")))
    val context = SSLContextFactory.createClientContext(config)
    val socket = SocketChannel.open()
    try {
      val error = intercept[IllegalArgumentException] {
        SSLSocketChannel.client(socket, context, "localhost", 443, namedGroups = config.namedGroups)
      }
      assert(error.getMessage.contains("NoSuchGroup"), error.getMessage)
      assert(error.getMessage.contains("Supported named groups"), error.getMessage)
    } finally socket.close()
  }

  /** Fails with the runtime requirement when the default engine lacks the hybrid group. */
  private def requireHybridKeyExchange(): Unit = {
    val context = SSLContextFactory.createClientContext(TlsConfig.tls13Only)
    val engine = context.createSSLEngine("localhost", 443)
    engine.setUseClientMode(true)

    val groups = Option(engine.getSSLParameters.getNamedGroups).map(_.toList).getOrElse(Nil)

    assert(
      groups.exists(_.equalsIgnoreCase(hybridGroup)),
      s"X25519MLKEM768 must be in the default named groups; $runtimeRequirement. Got: ${groups.mkString(", ")}"
    )
  }
}
