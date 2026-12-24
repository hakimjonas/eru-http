package net.ghoula.eru.http.acme

import munit.FunSuite

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import scala.jdk.CollectionConverters.*
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.server.*
import net.ghoula.eru.prelude.*

import TestHelpers.*

/** End-to-end provisioning against a stub ACME server served by eru-http's own HttpServer.
  *
  * The stub implements just enough of RFC 8555 for the client's state machine (directory, nonce,
  * account, order, authorization, challenge, finalize, certificate download) and answers
  * authorizations as immediately-valid — the challenge token→key-authorization mapping is still
  * verified separately through the responder. The issued "certificate" is a real X.509 leaf
  * generated once with `keytool`, so the keystore writer's PKCS12 output is loadable and
  * inspectable with the JDK's own KeyStore API.
  */
class AcmeProvisionerIntegrationSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  // ------------------------------------------------------------------
  // Stub ACME server
  // ------------------------------------------------------------------

  /** A CA-signed leaf with an AuthorityKeyIdentifier (keytool), PEM-wrapped. */
  private def stubCertificatePem: String = {
    val dir = Files.createTempDirectory("acme-stub-cert")
    val caStore = dir.resolve("ca.p12")
    val leafStore = dir.resolve("leaf.p12")
    val csr = dir.resolve("leaf.csr")
    val leafPem = dir.resolve("leaf.pem")

    def keytool(args: String*): Unit = {
      val process = ProcessBuilder(args*).redirectErrorStream(true).start()
      val output = process.getInputStream.readAllBytes()
      assert(process.waitFor(60, TimeUnit.SECONDS), "keytool did not finish")
      assertEquals(process.exitValue(), 0, s"keytool failed:\n${new String(output)}")
    }

    keytool(
      "keytool",
      "-genkeypair",
      "-alias",
      "ca",
      "-keyalg",
      "EC",
      "-keysize",
      "256",
      "-dname",
      "CN=ARI Stub CA",
      "-validity",
      "365",
      "-storetype",
      "PKCS12",
      "-keystore",
      caStore.toString,
      "-storepass",
      "stubpass",
      "-keypass",
      "stubpass",
      "-ext",
      "bc:c=ca:true"
    )
    keytool(
      "keytool",
      "-genkeypair",
      "-alias",
      "leaf",
      "-keyalg",
      "EC",
      "-keysize",
      "256",
      "-dname",
      "CN=issued.example.com",
      "-validity",
      "90",
      "-storetype",
      "PKCS12",
      "-keystore",
      leafStore.toString,
      "-storepass",
      "stubpass",
      "-keypass",
      "stubpass"
    )
    keytool(
      "keytool",
      "-certreq",
      "-alias",
      "leaf",
      "-keystore",
      leafStore.toString,
      "-storepass",
      "stubpass",
      "-file",
      csr.toString
    )
    keytool(
      "keytool",
      "-gencert",
      "-alias",
      "ca",
      "-keystore",
      caStore.toString,
      "-storepass",
      "stubpass",
      "-infile",
      csr.toString,
      "-outfile",
      leafPem.toString,
      "-rfc",
      "-validity",
      "90",
      "-ext",
      "san=dns:issued.example.com"
    )
    Files.readString(leafPem)
  }

  private sealed trait AriStub
  private object AriStub {
    case object NotFound extends AriStub
    final case class Window(
      window: (Int, Instant, Instant) => (Instant, Instant),
      retryAfterSeconds: Long
    ) extends AriStub
  }

  private final case class StubServer(
    address: ServerAddress,
    shutdown: Eru[HttpError, Unit],
    orderCount: AtomicInteger,
    orderPayloads: CopyOnWriteArrayList[Json],
    ariRequestCount: AtomicInteger
  )

  private def startStubServer(certPem: String, ari: Option[AriStub] = None): Eru[HttpError, StubServer] = {
    val orderCount = new AtomicInteger(0)
    val orderPayloads = new CopyOnWriteArrayList[Json]()
    val ariRequestCount = new AtomicInteger(0)
    val (leafNotBefore, leafNotAfter) = Pem
      .decodeChain(certPem)
      .toOption
      .flatMap(_.headOption)
      .map(cert => (cert.getNotBefore.toInstant, cert.getNotAfter.toInstant))
      .getOrElse((Instant.EPOCH, Instant.EPOCH.plusSeconds(86400)))
    val nonceCounter = new AtomicInteger(0)
    // Resolved after bind: the stub's own URLs must carry the real port.
    val boundPort = new AtomicInteger(0)
    def url(path: String): String = s"http://localhost:${boundPort.get()}$path"

    def json(status: StatusCode, body: Json, location: Option[String] = None): Eru[HttpError, Response[Body]] = {
      val headersEffect = Headers.empty
        .add("Replay-Nonce", s"stub-nonce-${nonceCounter.incrementAndGet()}")
        .flatMap(h =>
          location match {
            case Some(l) => h.add("Location", l)
            case None => Eru.succeed(h)
          }
        )
        .flatMap(_.add("Content-Type", "application/json"))
        .flatMap(_.add("Content-Length", body.encode.length.toString))
      headersEffect
        .map(headers => Response(status, headers, Body.Text(body.encode)))
        .mapError(e => HttpError.NetworkError(s"header error: $e", None))
    }

    val handler: RequestHandler = request => {
      val path = request.uri.path
      // The server delivers request bodies as Body.Binary regardless of content type.
      val bodyText = request.body match {
        case Body.Binary(bytes, _) => new String(bytes.unsafeArray, java.nio.charset.StandardCharsets.UTF_8)
        case t: Body.Text => t.value
        case _ => ""
      }
      if request.method == Method.GET && path == "/directory" then {
        val fields = List(
          "newNonce" -> Json.str(url("/new-nonce")),
          "newAccount" -> Json.str(url("/new-account")),
          "newOrder" -> Json.str(url("/new-order"))
        ) ++ ari.map(_ => "renewalInfo" -> Json.str(url("/renewal-info")))
        json(StatusCode.Ok, Json.obj(fields*))
      } else if request.method == Method.GET && path == "/new-nonce" then json(StatusCode.Ok, Json.Obj(Nil))
      else if request.method == Method.POST && path == "/new-account" then {
        // Validate the JWS envelope exists (protected decodes, JWK embedded).
        val envelope = Json.parse(bodyText).toOption
        val hasJwk = envelope.flatMap(_.stringField("protected")).flatMap { p =>
          Json.parse(new String(Jose.b64uDecode(p), "US-ASCII")).toOption.flatMap(_.field("jwk"))
        }
        hasJwk match {
          case Some(_) =>
            json(StatusCode.Created, Json.Obj(Nil), location = Some(url("/account/1")))
          case None =>
            Eru.succeed(
              Response(
                StatusCode.BadRequest,
                Headers.empty,
                Body.Text(s"envelope must embed a JWK; got: ${bodyText.take(200)}")
              )
            )
        }
      } else if request.method == Method.POST && path == "/new-order" then {
        orderCount.incrementAndGet(): Unit
        Json
          .parse(bodyText)
          .toOption
          .flatMap(_.stringField("payload"))
          .flatMap(payload => Json.parse(new String(Jose.b64uDecode(payload), "US-ASCII")).toOption)
          .foreach { payload =>
            orderPayloads.add(payload)
            ()
          }
        json(
          StatusCode.Created,
          Json.obj(
            "status" -> Json.str("pending"),
            "identifiers" -> Json.Arr(
              List(Json.obj("type" -> Json.str("dns"), "value" -> Json.str("issued.example.com")))
            ),
            "authorizations" -> Json.Arr(List(Json.str(url("/authz/1")))),
            "finalize" -> Json.str(url("/finalize/1"))
          ),
          location = Some(url("/order/1"))
        )
      } else if request.method == Method.POST && path == "/authz/1" || path == "/order/1" then
        json(
          StatusCode.Ok,
          if path == "/authz/1" then
            Json.obj(
              "status" -> Json.str("valid"),
              "identifiers" -> Json.Arr(
                List(Json.obj("type" -> Json.str("dns"), "value" -> Json.str("issued.example.com")))
              ),
              "challenges" -> Json.Arr(
                List(
                  Json.obj(
                    "type" -> Json.str("http-01"),
                    "url" -> Json.str(url("/challenge/1")),
                    "token" -> Json.str("stub-token")
                  )
                )
              )
            )
          else
            Json.obj(
              "status" -> Json.str("valid"),
              "finalize" -> Json.str(url("/finalize/1")),
              "certificate" -> Json.str(url("/cert/1"))
            )
        )
      else if request.method == Method.POST && path == "/challenge/1" then json(StatusCode.Ok, Json.Obj(Nil))
      else if request.method == Method.POST && path == "/finalize/1" then
        json(
          StatusCode.Ok,
          Json.obj(
            "status" -> Json.str("valid"),
            "certificate" -> Json.str(url("/cert/1"))
          )
        )
      else if request.method == Method.POST && path == "/cert/1" then {
        val headersEffect = Headers.empty
          .add("Replay-Nonce", s"stub-nonce-${nonceCounter.incrementAndGet()}")
          .flatMap(_.add("Content-Type", "application/pem-certificate-chain"))
          .flatMap(_.add("Content-Length", certPem.length.toString))
        headersEffect
          .map(headers => Response(StatusCode.Ok, headers, Body.Text(certPem)))
          .mapError(e => HttpError.NetworkError(s"header error: $e", None))
      } else if request.method == Method.GET && path.startsWith("/renewal-info/") then {
        ariRequestCount.incrementAndGet(): Unit
        ari match {
          case None | Some(AriStub.NotFound) =>
            Eru.succeed(Response(StatusCode.NotFound, Headers.empty, Body.Text("no renewal info")))
          case Some(AriStub.Window(window, retryAfterSeconds)) =>
            val (start, end) = window(orderCount.get(), leafNotBefore, leafNotAfter)
            val body = Json.obj(
              "suggestedWindow" -> Json.obj(
                "start" -> Json.str(start.toString),
                "end" -> Json.str(end.toString)
              ),
              "explanationURL" -> Json.str(url("/renewal-info/explanation"))
            )
            val headersEffect = Headers.empty
              .add("Replay-Nonce", s"stub-nonce-${nonceCounter.incrementAndGet()}")
              .flatMap(_.add("Retry-After", retryAfterSeconds.toString))
              .flatMap(_.add("Content-Type", "application/json"))
              .flatMap(_.add("Content-Length", body.encode.length.toString))
            headersEffect
              .map(headers => Response(StatusCode.Ok, headers, Body.Text(body.encode)))
              .mapError(e => HttpError.NetworkError(s"header error: $e", None))
        }
      } else Eru.succeed(Response(StatusCode.NotFound, Headers.empty, Body.Text("no such resource")))
    }

    HttpServer
      .create(HttpServerConfig.localhost.withPort(0), handler)
      .flatMap(_.start.map { addr =>
        boundPort.set(addr.port)
        StubServer(addr, Eru.unit, orderCount, orderPayloads, ariRequestCount)
      })
  }

  // ------------------------------------------------------------------
  // Tests
  // ------------------------------------------------------------------

  private def writeAcmeKeyPair(storePath: Path, baseName: String): Unit = {
    val (privatePem, publicPem) = Pem.encodeKeyPair(AcmeClient.generateKeyPair())
    Files.writeString(storePath.resolve(s"$baseName.pem"), privatePem): Unit
    Files.writeString(storePath.resolve(s"$baseName-public.pem"), publicPem): Unit
  }

  private def deleteRecursively(root: Path): Unit =
    Try {
      if Files.exists(root) then {
        val stream = Files.walk(root)
        try stream.sorted(java.util.Comparator.reverseOrder()).forEach(p => Try(Files.delete(p)): Unit)
        finally stream.close()
      }
    }: Unit

  private def posixMode(path: Path): String =
    java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

  test("AcmeProvisioner: full issuance flow produces a loadable PKCS12 TlsConfig") {
    val certPem = stubCertificatePem
    val stub = startStubServer(certPem).assertSuccess

    val result = Try {
      val responder = AcmeHttp01.create()
      val storePath = Files.createTempDirectory("acme-store")
      val config = AcmeConfig(
        domains = List("issued.example.com"),
        contactEmail = "ops@example.com",
        directoryUrl = Some(s"http://localhost:${stub.address.port}/directory"),
        storePath = storePath,
        keyStorePassword = "test-keystore-password",
        renewalCheckInterval = java.time.Duration.ofHours(24) // must not fire during the test
      )
      AcmeProvisioner.start(config, responder).assertSuccess
    }

    // Stop the stub whether or not provisioning succeeded.
    val provisioner = result.toOption
    provisioner.foreach(p => p.stop().unsafeRunSync())

    stub.shutdown.attempt.unsafeRunSync(): Unit

    val p = result.get
    val tlsConfig = p.tlsConfig
    val p12Path = Path.of(tlsConfig.keyStorePath.get)
    assert(Files.exists(p12Path), s"keystore missing at $p12Path")
    assertEquals(tlsConfig.keyStorePassword, Some("test-keystore-password"))

    // The keystore loads with the JDK and carries the stub-issued chain under the domain alias.
    val keyStore = KeyStore.getInstance("PKCS12")
    val in = Files.newInputStream(p12Path)
    try keyStore.load(in, "test-keystore-password".toCharArray)
    finally in.close()
    assert(keyStore.containsAlias("issued.example.com"))
    val chain = keyStore.getCertificateChain("issued.example.com")
    assertEquals(chain.length, 1)
    val leaf = chain(0) match {
      case x509: java.security.cert.X509Certificate => x509
      case other => fail(s"expected X509Certificate, got ${other.getClass.getName}")
    }
    assertEquals(leaf.getSubjectX500Principal.getName, "CN=issued.example.com")
    assert(Option(keyStore.getKey("issued.example.com", "test-keystore-password".toCharArray)).isDefined)

    // PEM copies exist alongside the keystore.
    assert(Files.exists(p12Path.getParent.resolve("cert.pem")))
    assert(Files.exists(p12Path.getParent.resolve("key.pem")))

    if Files.getFileStore(p12Path.getParent).supportsFileAttributeView("posix") then {
      def mode(path: Path): String =
        java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path))
      assertEquals(mode(p12Path.getParent), "rwx------", "keystore directory must be 0700")
      assertEquals(mode(p12Path), "rw-------", "PKCS12 keystore must be 0600")
      assertEquals(mode(p12Path.getParent.resolve("key.pem")), "rw-------", "private key PEM must be 0600")
    }

    // The responder saw and registered the challenge key authorization.
    val responderSnapshot = p.responder.snapshot
    assert(responderSnapshot.isEmpty, "challenge registry must be cleared after issuance")
  }

  test("AcmeProvisioner: existing permissive storePath is tightened to 0700 on POSIX") {
    val root = Files.createTempDirectory("acme-store-mode")
    try {
      assume(Files.getFileStore(root).supportsFileAttributeView("posix"), "POSIX file attributes unavailable")
      val storePath = root.resolve("store")
      Files.createDirectories(storePath)
      Files.setPosixFilePermissions(
        storePath,
        java.nio.file.attribute.PosixFilePermissions.fromString("rwxr-xr-x")
      )
      // Pre-existing key files keep loadOrCreateKey from tightening the store path itself, so this
      // arm observes startWith's own store-path permission step.
      writeAcmeKeyPair(storePath, "account-key")
      writeAcmeKeyPair(storePath, "server-key")

      val certPem = stubCertificatePem
      val stub = startStubServer(certPem).assertSuccess
      val responder = AcmeHttp01.create()
      val config = AcmeConfig(
        domains = List("issued.example.com"),
        contactEmail = "ops@example.com",
        directoryUrl = Some(s"http://localhost:${stub.address.port}/directory"),
        storePath = storePath,
        keyStorePassword = "test-keystore-password",
        renewalCheckInterval = java.time.Duration.ofHours(24)
      )
      var provisioner: Option[AcmeProvisioner] = None
      try {
        provisioner = Some(
          AcmeProvisioner
            .startWith(config, responder, () => Instant.now(), () => 0.0, startLoop = false)
            .assertSuccess
        )
        assertEquals(posixMode(storePath), "rwx------", "store path must be 0700")
      } finally {
        provisioner.foreach(_.stop().unsafeRunSync())
        stub.shutdown.attempt.unsafeRunSync(): Unit
      }
    } finally deleteRecursively(root)
  }

  test("AcmeProvisioner: fresh storePath is created with mode 0700 on POSIX") {
    val root = Files.createTempDirectory("acme-store-fresh-mode")
    try {
      assume(Files.getFileStore(root).supportsFileAttributeView("posix"), "POSIX file attributes unavailable")
      val storePath = root.resolve("fresh-store")
      assert(!Files.exists(storePath), "fresh store path must not exist before provisioning")

      val certPem = stubCertificatePem
      val stub = startStubServer(certPem).assertSuccess
      val responder = AcmeHttp01.create()
      val config = AcmeConfig(
        domains = List("issued.example.com"),
        contactEmail = "ops@example.com",
        directoryUrl = Some(s"http://localhost:${stub.address.port}/directory"),
        storePath = storePath,
        keyStorePassword = "test-keystore-password",
        renewalCheckInterval = java.time.Duration.ofHours(24)
      )
      var provisioner: Option[AcmeProvisioner] = None
      try {
        provisioner = Some(
          AcmeProvisioner
            .startWith(config, responder, () => Instant.now(), () => 0.0, startLoop = false)
            .assertSuccess
        )
        assert(Files.exists(storePath), "store path must exist after provisioning")
        assertEquals(posixMode(storePath), "rwx------", "fresh store path must be 0700")
      } finally {
        provisioner.foreach(_.stop().unsafeRunSync())
        stub.shutdown.attempt.unsafeRunSync(): Unit
      }
    } finally deleteRecursively(root)
  }

  test("AcmeProvisioner: a still-valid stored certificate is reused without issuance") {
    val certPem = stubCertificatePem

    val storePath = Files.createTempDirectory("acme-store-reuse")
    val responder = AcmeHttp01.create()
    def configFor(stub: StubServer): AcmeConfig = AcmeConfig(
      domains = List("issued.example.com"),
      contactEmail = "ops@example.com",
      directoryUrl = Some(s"http://localhost:${stub.address.port}/directory"),
      storePath = storePath,
      keyStorePassword = "test-keystore-password",
      renewalCheckInterval = java.time.Duration.ofHours(24)
    )

    val stub1 = startStubServer(certPem).assertSuccess
    val p1 = AcmeProvisioner.start(configFor(stub1), responder).assertSuccess
    p1.stop().unsafeRunSync()
    stub1.shutdown.attempt.unsafeRunSync(): Unit
    assertEquals(stub1.orderCount.get(), 1)

    // Second start against a fresh stub: no newOrder traffic — the stored cert is reused.
    val stub2 = startStubServer(certPem).assertSuccess
    val p2 = AcmeProvisioner.start(configFor(stub2), responder).assertSuccess
    p2.stop().unsafeRunSync()
    stub2.shutdown.attempt.unsafeRunSync(): Unit
    assertEquals(stub2.orderCount.get(), 0, "stored certificate must be reused without a new order")
    assert(Files.exists(Path.of(p2.tlsConfig.keyStorePath.get)))
  }

  test("AcmeHttp01: serves the registered key authorization and 404s unknown tokens") {
    val responder = AcmeHttp01.create()
    responder.register("tok-42", "tok-42.thumbprint-value")

    val handler = AcmeHttp01.challengeHandler(responder)
    val uri = Uri.parse("http://localhost:80/.well-known/acme-challenge/tok-42").assertSuccess
    val response = handler(Request.get(uri)).assertSuccess
    assertEquals(response.status, StatusCode.Ok)
    assertEquals(
      response.body match {
        case t: Body.Text => Some(t.value)
        case _ => None
      },
      Some("tok-42.thumbprint-value")
    )

    val unknown = Uri.parse("http://localhost:80/.well-known/acme-challenge/nope").assertSuccess
    val missing = handler(Request.get(unknown)).assertSuccess
    assertEquals(missing.status, StatusCode.NotFound)
  }

  test("AcmeClient: account key material is private on POSIX") {
    val root = Files.createTempDirectory("acme-key-mode")
    assume(Files.getFileStore(root).supportsFileAttributeView("posix"), "POSIX file attributes unavailable")

    val dir = root.resolve("nested")
    val keyPath = dir.resolve("account.pem")
    AcmeClient.loadOrCreateKey(keyPath, "account key").assertSuccess

    def mode(path: Path): String =
      java.nio.file.attribute.PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    assertEquals(mode(dir), "rwx------", "key directory must be 0700")
    assertEquals(mode(keyPath), "rw-------", "private key must be 0600")
  }

  test("AcmeProvisioner: ARI schedule is persisted and renewal sends replaces") {
    val certPem = stubCertificatePem
    val leaf = Pem.decodeChain(certPem).toOption.flatMap(_.headOption).getOrElse(fail("stub certificate is unreadable"))
    val expectedCertId = Ari.certId(leaf).getOrElse(fail("stub leaf has no AKI"))

    val ari = AriStub.Window(
      (orderCount, notBefore, notAfter) =>
        if orderCount < 2 then (notBefore, notBefore.plusSeconds(3600))
        else (notAfter.minusSeconds(3600), notAfter.minusSeconds(1800)),
      retryAfterSeconds = 3600
    )
    val stub = startStubServer(certPem, Some(ari)).assertSuccess
    val storePath = Files.createTempDirectory("acme-ari-store")
    val responder = AcmeHttp01.create()
    val config = AcmeConfig(
      domains = List("issued.example.com"),
      contactEmail = "ops@example.com",
      directoryUrl = Some(s"http://localhost:${stub.address.port}/directory"),
      storePath = storePath,
      keyStorePassword = "test-keystore-password",
      renewalCheckInterval = java.time.Duration.ofHours(24)
    )

    val provisioner = AcmeProvisioner
      .startWith(config, responder, () => Instant.now(), () => 0.0, startLoop = false)
      .assertSuccess

    try {
      assertEquals(stub.orderCount.get(), 1)

      assert(provisioner.runRenewalCheck().assertSuccess, "a past ARI window must renew")
      assertEquals(stub.orderCount.get(), 2)

      val payloads = stub.orderPayloads.asScala.toList
      assertEquals(payloads.length, 2, s"expected two orders, got $payloads")
      assertEquals(payloads.head.field("replaces"), None)
      assertEquals(payloads(1).stringField("replaces"), Some(expectedCertId))

      assert(!provisioner.runRenewalCheck().assertSuccess, "a future ARI window must not renew")
      assertEquals(stub.orderCount.get(), 2)

      val renewalAt = AcmeProvisioner.readInstant(AcmeProvisioner.renewalAtPath(config)).get
      assert(renewalAt.isAfter(Instant.now()), s"renewal-at should be in the future: $renewalAt")
      val nextCheck = AcmeProvisioner.readInstant(AcmeProvisioner.ariNextCheckPath(config)).get
      assert(nextCheck.isAfter(Instant.now().plusSeconds(3000)), s"unexpected next check: $nextCheck")
    } finally {
      provisioner.stop().unsafeRunSync()
      stub.shutdown.attempt.unsafeRunSync(): Unit
    }
  }

  test("AcmeProvisioner: ARI is re-queried only once ari-next-check has passed") {
    val certPem = stubCertificatePem
    val notBefore = KeystoreWriter
      .leafValidity(certPem)
      .toOption
      .map(_._1)
      .getOrElse(fail("stub certificate is unreadable"))
    // Two days into the leaf lifetime: the past-window step below needs a window that is
    // inside the leaf's validity and still before `now`.
    val t = notBefore.plus(java.time.Duration.ofDays(2))
    val clock = new AtomicReference[Instant](t)
    val window = new AtomicReference[(Instant, Instant)](
      (t.plus(java.time.Duration.ofDays(10)), t.plus(java.time.Duration.ofDays(12)))
    )
    val ari = AriStub.Window((_, _, _) => window.get(), retryAfterSeconds = 6 * 3600)
    val stub = startStubServer(certPem, Some(ari)).assertSuccess
    val storePath = Files.createTempDirectory("acme-ari-requery")
    val responder = AcmeHttp01.create()
    val config = AcmeConfig(
      domains = List("issued.example.com"),
      contactEmail = "ops@example.com",
      directoryUrl = Some(s"http://localhost:${stub.address.port}/directory"),
      storePath = storePath,
      keyStorePassword = "test-keystore-password",
      renewalCheckInterval = java.time.Duration.ofHours(24)
    )

    val provisioner = AcmeProvisioner
      .startWith(config, responder, () => clock.get(), () => 0.5, startLoop = false)
      .assertSuccess

    def renewalAt: Option[Instant] = AcmeProvisioner.readInstant(AcmeProvisioner.renewalAtPath(config))

    try {
      assertEquals(stub.ariRequestCount.get(), 0)
      assert(!provisioner.runRenewalCheck().assertSuccess, "a future ARI window must not renew")
      assertEquals(stub.ariRequestCount.get(), 1)
      assertEquals(renewalAt, Some(t.plus(java.time.Duration.ofDays(11))))
      assertEquals(
        AcmeProvisioner.readInstant(AcmeProvisioner.ariNextCheckPath(config)),
        Some(t.plus(java.time.Duration.ofHours(6)))
      )

      // Before ari-next-check: no query, no renewal.
      clock.set(t.plus(java.time.Duration.ofHours(1)))
      assert(!provisioner.runRenewalCheck().assertSuccess, "no query is due before ari-next-check")
      assertEquals(stub.ariRequestCount.get(), 1)
      assertEquals(renewalAt, Some(t.plus(java.time.Duration.ofDays(11))))

      // At T+7h ari-next-check (T+6h) has passed: the query runs again and the new window wins.
      clock.set(t.plus(java.time.Duration.ofHours(7)))
      window.set((t.plus(java.time.Duration.ofDays(7)), t.plus(java.time.Duration.ofDays(8))))
      assert(!provisioner.runRenewalCheck().assertSuccess, "the new window is still in the future")
      assertEquals(stub.ariRequestCount.get(), 2)
      assertEquals(renewalAt, Some(t.plus(java.time.Duration.ofDays(7).plus(java.time.Duration.ofHours(12)))))

      // A past window renews; the third query is what observes it. Step 3 persisted a
      // T+13h next check (T+7h + 6h), so the clock must pass it first; T+13h is the
      // boundary, where the query is due.
      clock.set(t.plus(java.time.Duration.ofHours(13)))
      window.set((t.minus(java.time.Duration.ofDays(2)), t.minus(java.time.Duration.ofDays(1))))
      assert(provisioner.runRenewalCheck().assertSuccess, "a past ARI window must renew")
      assertEquals(stub.ariRequestCount.get(), 3)
      assertEquals(stub.orderCount.get(), 2)
    } finally {
      provisioner.stop().unsafeRunSync()
      stub.shutdown.attempt.unsafeRunSync(): Unit
    }
  }

  test("AcmeProvisioner: ARI 404 falls back to the C1 schedule") {
    val certPem = stubCertificatePem
    val stub = startStubServer(certPem, Some(AriStub.NotFound)).assertSuccess
    val storePath = Files.createTempDirectory("acme-ari-404")
    val responder = AcmeHttp01.create()
    val config = AcmeConfig(
      domains = List("issued.example.com"),
      contactEmail = "ops@example.com",
      directoryUrl = Some(s"http://localhost:${stub.address.port}/directory"),
      storePath = storePath,
      keyStorePassword = "test-keystore-password",
      renewalCheckInterval = java.time.Duration.ofHours(24)
    )

    val provisioner = AcmeProvisioner
      .startWith(config, responder, () => Instant.now(), () => 0.0, startLoop = false)
      .assertSuccess

    try {
      assertEquals(stub.orderCount.get(), 1)
      assert(!provisioner.runRenewalCheck().assertSuccess, "ARI 404 must not renew a 90-day leaf")
      assertEquals(stub.orderCount.get(), 1)

      val pem = storePath.resolve("issued.example.com/cert.pem")
      val (notBefore, notAfter) = KeystoreWriter
        .leafValidity(Files.readString(pem))
        .toOption
        .getOrElse(fail("stored leaf is unreadable"))
      val expected = AcmeProvisioner.renewAt(notBefore, notAfter, config.renewBefore)
      assertEquals(AcmeProvisioner.readInstant(AcmeProvisioner.renewalAtPath(config)), Some(expected))

      val nextCheck = AcmeProvisioner.readInstant(AcmeProvisioner.ariNextCheckPath(config)).get
      val now = Instant.now()
      assert(nextCheck.isAfter(now.plusSeconds(5 * 3600)), s"expected the 6h fallback, got $nextCheck")
      assert(nextCheck.isBefore(now.plusSeconds(7 * 3600)), s"expected the 6h fallback, got $nextCheck")
    } finally {
      provisioner.stop().unsafeRunSync()
      stub.shutdown.attempt.unsafeRunSync(): Unit
    }
  }
}
