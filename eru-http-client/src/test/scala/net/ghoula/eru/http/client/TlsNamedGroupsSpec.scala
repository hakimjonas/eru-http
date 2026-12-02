package net.ghoula.eru.http.client

import munit.FunSuite

import java.nio.file.Files

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.server.*

/** Proves that HttpClientConfig forwards TlsConfig.namedGroups into the client engine.
  *
  * The server pins secp384r1. A client that ignored its own configuration would fall back to the
  * JVM defaults, which include secp384r1, and the handshake would succeed.
  */
class TlsNamedGroupsSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    super.afterAll()
  }

  test("HttpClient honors TlsConfig.namedGroups") {
    val (keyStorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
      val serverConfig = HttpServerConfig.localhost
        .withPort(0)
        .withTls(
          TlsConfig(
            protocols = List(TlsVersion.TLSv1_3),
            keyStorePath = Some(keyStorePath.toString),
            keyStorePassword = Some(password),
            namedGroups = Some(List("secp384r1"))
          )
        )
      val clientConfig = HttpClientConfig.default.copy(
        tlsConfig = TlsConfig.insecure.copy(
          protocols = List(TlsVersion.TLSv1_3),
          namedGroups = Some(List("x25519"))
        )
      )

      val outcome = HttpServer
        .scoped(serverConfig)(handler) { server =>
          for {
            address <- server.start
            result <- HttpClient.scoped(clientConfig) { client =>
              for {
                uri <- Uri
                  .parse(s"https://localhost:${address.port}/")
                  .mapError(error => HttpError.InvalidUri(error))
                result <- client.send(Request.get(uri)).attempt
              } yield result
            }
          } yield result
        }
        .assertSuccess

      outcome match {
        case Result.Failure(HttpError.NetworkError(message, cause)) =>
          assert(message.startsWith("TLS handshake failed"), message)
          cause match {
            case Some(_: javax.net.ssl.SSLException) => ()
            case Some(_: java.io.EOFException) => ()
            case other => fail(s"expected a handshake failure cause, got $other")
          }
        case Result.Failure(other) => fail(s"expected a network error, got $other")
        case Result.Success(response) => fail(s"the handshake must fail; got ${response.status}")
      }
    } finally Files.deleteIfExists(keyStorePath): Unit
  }

  test("HttpClient completes a request when client and server share a named group") {
    val (keyStorePath, password) = TestKeystores.generateSelfSignedKeystore()

    try {
      val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.text("ok")))
      val serverConfig = HttpServerConfig.localhost
        .withPort(0)
        .withTls(
          TlsConfig(
            protocols = List(TlsVersion.TLSv1_3),
            keyStorePath = Some(keyStorePath.toString),
            keyStorePassword = Some(password),
            namedGroups = Some(List("secp384r1"))
          )
        )
      val clientConfig = HttpClientConfig.default.copy(
        tlsConfig = TlsConfig.insecure.copy(
          protocols = List(TlsVersion.TLSv1_3),
          namedGroups = Some(List("secp384r1"))
        )
      )

      val outcome = HttpServer
        .scoped(serverConfig)(handler) { server =>
          for {
            address <- server.start
            result <- HttpClient.scoped(clientConfig) { client =>
              for {
                uri <- Uri
                  .parse(s"https://localhost:${address.port}/")
                  .mapError(error => HttpError.InvalidUri(error))
                result <- client.send(Request.get(uri)).attempt
              } yield result
            }
          } yield result
        }
        .assertSuccess

      outcome match {
        case Result.Success(response) => assertEquals(response.status, StatusCode.Ok)
        case Result.Failure(other) => fail(s"the shared named group must complete the request, got $other")
      }
    } finally Files.deleteIfExists(keyStorePath): Unit
  }
}
