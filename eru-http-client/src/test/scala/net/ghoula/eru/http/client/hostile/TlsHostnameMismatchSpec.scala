package net.ghoula.eru.http.client.hostile

import java.nio.file.{Files, Path, Paths}
import java.util.concurrent.atomic.AtomicInteger
import scala.sys.process.*
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.hostile.HostileTestBase
import net.ghoula.eru.http.server.*
import net.ghoula.eru.prelude.*

/** Hostile test for client TLS hostname verification.
  *
  * The client trusts all certificates (`trustAll = true`) and keeps `verifyHostname = true`, which
  * isolates hostname verification from certificate trust. A server presenting a certificate for
  * `localhost` must succeed; a server presenting a certificate for a different hostname must fail
  * the TLS handshake before the request handler runs.
  */
class TlsHostnameMismatchSpec extends HostileTestBase {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private def clientConfig: HttpClientConfig =
    HttpClientConfig.default.copy(
      tlsConfig = TlsConfig.default.copy(trustAll = true, verifyHostname = true)
    )

  private def parseUri(url: String): Eru[HttpError, Uri] =
    Uri.parse(url).mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid URI: ${e.reason}", e.rfc)))

  private def deleteKeystore(path: Path): Unit = {
    Try(Files.deleteIfExists(path)): Unit
    Option(path.getParent).foreach(parent => Try(Files.deleteIfExists(parent)): Unit)
  }

  private def generateWrongHostKeystore(): (Path, String) = {
    val jdkBin = Paths.get(Option(System.getProperty("java.home")).getOrElse(""), "bin")
    val keytool = Seq(jdkBin.resolve("keytool"), jdkBin.resolve("keytool.exe"))
      .find(Files.isExecutable)
      .map(_.toString)
      .getOrElse("keytool")
    val password = "testpassword"
    val tempDir = Files.createTempDirectory("tls-test-wrong-host-")
    val tempFile = tempDir.resolve("keystore.p12")
    val cmd = Seq(
      keytool,
      "-genkeypair",
      "-alias",
      "server",
      "-keyalg",
      "RSA",
      "-keysize",
      "2048",
      "-validity",
      "365",
      "-keystore",
      tempFile.toString,
      "-storepass",
      password,
      "-keypass",
      password,
      "-dname",
      "CN=wrong.example,O=Test,L=Test,C=US",
      "-ext",
      "san=dns:wrong.example",
      "-storetype",
      "PKCS12"
    )
    val exitCode = cmd.!(ProcessLogger(_ => (), _ => ()))
    if exitCode != 0 then throw new RuntimeException(s"keytool failed with exit code $exitCode")
    (tempFile, password)
  }

  test("TLS hostname match: localhost certificate succeeds under trust-all and verifyHostname") {
    requireHostileMode()

    val (keystorePath, password) = TestKeystores.generateSelfSignedKeystore()
    try {
      val handlerCalls = new AtomicInteger(0)
      val handler: RequestHandler = _ => {
        handlerCalls.incrementAndGet(): Unit
        Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("matched")))
      }
      val tlsConfig = TlsConfig.default.copy(
        keyStorePath = Some(keystorePath.toString),
        keyStorePassword = Some(password)
      )
      val serverConfig = HttpServerConfig.localhost.withPort(0).withTls(tlsConfig)

      val program = HttpServer.scoped(serverConfig)(handler) { server =>
        for {
          addr <- server.start
          uri <- parseUri(s"https://localhost:${addr.port}/")
          response <- HttpClient.scoped(clientConfig) { client =>
            client.send(Request.get(uri))
          }
        } yield {
          assertEquals(response.status, StatusCode.Ok)
          assertEquals(response.body.asString(Charset.UTF8), "matched")
          assertEquals(handlerCalls.get(), 1)
        }
      }

      program.assertSuccess
    } finally deleteKeystore(keystorePath)
  }

  test("TLS hostname mismatch: wrong-host certificate fails handshake before the handler runs") {
    requireHostileMode()

    val (keystorePath, password) = generateWrongHostKeystore()
    try {
      val handlerCalls = new AtomicInteger(0)
      val handler: RequestHandler = _ => {
        handlerCalls.incrementAndGet(): Unit
        Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("unexpected")))
      }
      val tlsConfig = TlsConfig.default.copy(
        keyStorePath = Some(keystorePath.toString),
        keyStorePassword = Some(password)
      )
      val serverConfig = HttpServerConfig.localhost.withPort(0).withTls(tlsConfig)

      val program = HttpServer.scoped(serverConfig)(handler) { server =>
        for {
          addr <- server.start
          uri <- parseUri(s"https://localhost:${addr.port}/")
          result <- HttpClient
            .scoped(clientConfig) { client =>
              client.send(Request.get(uri))
            }
            .attempt
        } yield {
          result match {
            case Result.Success(response) =>
              fail(s"Expected TLS handshake failure, got ${response.status}")
            case Result.Failure(HttpError.NetworkError(message, _)) =>
              assert(
                message.contains("TLS handshake failed"),
                s"Expected TLS handshake failure, got: $message"
              )
            case Result.Failure(other) => fail(s"Expected NetworkError, got $other")
          }
          assertEquals(handlerCalls.get(), 0)
        }
      }

      program.assertSuccess
    } finally deleteKeystore(keystorePath)
  }
}
