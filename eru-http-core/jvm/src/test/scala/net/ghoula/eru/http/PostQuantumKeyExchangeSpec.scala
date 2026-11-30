package net.ghoula.eru.http

import munit.FunSuite

import java.net.InetSocketAddress
import java.nio.channels.{ServerSocketChannel, SocketChannel}
import java.nio.file.{Files, Path}
import java.security.SecureRandom
import javax.net.ssl.{
  KeyManager,
  SSLContext,
  SSLContextSpi,
  SSLEngine,
  SSLParameters,
  SSLServerSocketFactory,
  SSLSessionContext,
  SSLSocketFactory,
  TrustManager
}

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

      val serverContext = pinnedContext(createServerContext(keyStorePath, password), hybridGroup)
      val clientContext = pinnedContext(
        SSLContextFactory.createClientContext(TlsConfig.tls13Only.copy(trustAll = true)),
        hybridGroup
      )

      @volatile var serverProtocol = ""
      @volatile var serverError: Option[Throwable] = None

      val serverThread = new Thread(() => {
        try {
          val clientSocket = serverSocket.accept()
          val serverSsl = SSLSocketChannel.server(clientSocket, serverContext, SSLSocketChannel.Http2Protocols)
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
        alpnProtocols = SSLSocketChannel.Http2Protocols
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

      val serverContext = createServerContext(keyStorePath, password)
      val clientContext = pinnedContext(
        SSLContextFactory.createClientContext(TlsConfig.tls13Only.copy(trustAll = true)),
        classicalGroup
      )

      @volatile var serverProtocol = ""
      @volatile var serverError: Option[Throwable] = None

      val serverThread = new Thread(() => {
        try {
          val clientSocket = serverSocket.accept()
          val serverSsl = SSLSocketChannel.server(clientSocket, serverContext, SSLSocketChannel.Http2Protocols)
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
        alpnProtocols = SSLSocketChannel.Http2Protocols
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

  private def createServerContext(keyStorePath: Path, password: String): SSLContext =
    SSLContextFactory.createServerContext(
      TlsConfig(
        protocols = List(TlsVersion.TLSv1_3),
        keyStorePath = Some(keyStorePath.toString),
        keyStorePassword = Some(password)
      )
    )

  private def pinnedContext(delegate: SSLContext, group: String): SSLContext =
    new GroupPinnedContext(delegate, Array(group))
}

/** SSLContextSpi that sets a fixed named-group list on every engine it creates.
  *
  * SSLSocketChannel's factories create their own engine, so the restriction is injected at context
  * level: the factories read the engine's SSLParameters, which already carry the pinned groups, and
  * write them back unchanged.
  */
private final class GroupPinnedSpi(delegate: SSLContext, groups: Array[String]) extends SSLContextSpi {

  private def pin(engine: SSLEngine): SSLEngine = {
    val parameters = engine.getSSLParameters
    parameters.setNamedGroups(groups)
    engine.setSSLParameters(parameters)
    engine
  }

  override protected def engineInit(
    keyManagers: Array[KeyManager],
    trustManagers: Array[TrustManager],
    secureRandom: SecureRandom
  ): Unit = delegate.init(keyManagers, trustManagers, secureRandom)

  override protected def engineGetClientSessionContext(): SSLSessionContext = delegate.getClientSessionContext

  override protected def engineGetServerSessionContext(): SSLSessionContext = delegate.getServerSessionContext

  override protected def engineCreateSSLEngine(): SSLEngine = pin(delegate.createSSLEngine())

  override protected def engineCreateSSLEngine(host: String, port: Int): SSLEngine =
    pin(delegate.createSSLEngine(host, port))

  override protected def engineGetSocketFactory(): SSLSocketFactory = delegate.getSocketFactory

  override protected def engineGetServerSocketFactory(): SSLServerSocketFactory = delegate.getServerSocketFactory

  override protected def engineGetDefaultSSLParameters(): SSLParameters =
    pin(delegate.createSSLEngine()).getSSLParameters

  override protected def engineGetSupportedSSLParameters(): SSLParameters = delegate.getSupportedSSLParameters
}

private final class GroupPinnedContext(delegate: SSLContext, groups: Array[String])
    extends SSLContext(new GroupPinnedSpi(delegate, groups), delegate.getProvider, delegate.getProtocol)
