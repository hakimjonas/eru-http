package net.ghoula.eru.http.server

import munit.FunSuite

import java.net.InetSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.{Files, Path}

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.server.TestHelpers.*

/** Proves that HttpServerConfig forwards TlsConfig.namedGroups into the accepted connection.
  *
  * The client uses a pinned group with no overlap. If the server ignored its configuration its
  * default group list would include the client's group and the handshake would succeed.
  */
class TlsNamedGroupsSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
  }

  private val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))

  private def serverConfig(keyStorePath: Path, password: String, groups: List[String]): HttpServerConfig =
    HttpServerConfig.localhost
      .withPort(0)
      .withTls(
        TlsConfig(
          protocols = List(TlsVersion.TLSv1_3),
          keyStorePath = Some(keyStorePath.toString),
          keyStorePassword = Some(password),
          namedGroups = Some(groups)
        )
      )

  /** Runs a TLS handshake against the server and returns the failure shape, or Right on success. */
  private def attemptHandshake(port: Int, groups: Option[List[String]]): Either[String, Unit] =
    try {
      val config = TlsConfig.tls13Only.copy(trustAll = true, namedGroups = groups)
      val context = SSLContextFactory.createClientContext(config)
      val socket = SocketChannel.open(new InetSocketAddress("localhost", port))
      val channel = SSLSocketChannel.client(
        socket,
        context,
        "localhost",
        port,
        verifyHostname = false,
        protocols = config.protocols,
        namedGroups = config.namedGroups
      )
      channel.readTimeoutMillis = 10000
      try {
        channel.doHandshake()
        Right(())
      } finally channel.close()
    } catch {
      case error: Throwable => Left(s"${error.getClass.getName}: ${error.getMessage}")
    }

  test("HttpServer honors TlsConfig.namedGroups") {
    val (keyStorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val outcome = HttpServer
        .scoped(serverConfig(keyStorePath, password, List("secp384r1")))(handler) { server =>
          for {
            address <- server.start
            result <- Eru.succeed(attemptHandshake(address.port, Some(List("x25519"))))
          } yield result
        }
        .assertSuccess

      assert(outcome.isLeft, s"the handshake must fail when no group is shared; got $outcome")
      val message = outcome.fold(identity, _ => "")
      assert(
        !message.startsWith("java.net.ConnectException"),
        s"the acceptor refused the connection: $message"
      )
      assert(
        message.startsWith("javax.net.ssl.") || message.startsWith("java.io.EOFException") ||
          message.startsWith("java.net.SocketException"),
        s"expected a handshake failure, got: $message"
      )
    } finally Files.deleteIfExists(keyStorePath): Unit
  }

  test("HttpServer completes a handshake when server and client share a named group") {
    val (keyStorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val outcome = HttpServer
        .scoped(serverConfig(keyStorePath, password, List("x25519")))(handler) { server =>
          for {
            address <- server.start
            result <- Eru.succeed(attemptHandshake(address.port, Some(List("x25519"))))
          } yield result
        }
        .assertSuccess

      assertEquals(outcome, Right(()))
    } finally Files.deleteIfExists(keyStorePath): Unit
  }

  test("a bad named group does not kill the acceptor") {
    val (keyStorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val (first, second) = HttpServer
        .scoped(serverConfig(keyStorePath, password, List("NoSuchGroup")))(handler) { server =>
          for {
            address <- server.start
            first <- Eru.succeed(attemptHandshake(address.port, None))
            second <- Eru.succeed(attemptHandshake(address.port, None))
          } yield (first, second)
        }
        .assertSuccess

      List(first, second).zipWithIndex.foreach { case (outcome, index) =>
        assert(outcome.isLeft, s"connection ${index + 1} must fail; got $outcome")
        val message = outcome.fold(identity, _ => "")
        assert(
          !message.startsWith("java.net.SocketTimeoutException"),
          s"connection ${index + 1}: the acceptor stopped answering (timeout): $message"
        )
        assert(
          !message.startsWith("java.net.ConnectException"),
          s"connection ${index + 1}: the acceptor refused the connection: $message"
        )
        // Both connections must reach the TLS layer and fail there. Which side observes the
        // close first is a TCP race: a peer alert surfaces as javax.net.ssl.* (or, after the
        // close, java.io.EOFException), a reset as java.net.SocketException.
        assert(
          message.startsWith("javax.net.ssl.") || message.startsWith("java.io.EOFException") ||
            message.startsWith("java.net.SocketException"),
          s"connection ${index + 1}: expected a handshake failure from a live acceptor, got: $message"
        )
      }
    } finally Files.deleteIfExists(keyStorePath): Unit
  }
}
