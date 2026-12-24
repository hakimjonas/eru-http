package net.ghoula.eru.http.acme

import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyPair
import java.time.Duration
import java.time.Instant
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.HttpClient

/** ACME provisioning: obtain (or reuse) a certificate, persist it as a PKCS12 keystore, hand back a
  * [[TlsConfig]], and keep both current.
  *
  * Usage:
  * {{{
  *   given runtime: EruRuntime = EruRuntime.shared
  *   val accountKey = AcmeClient.generateKeyPair()
  *   val responder  = AcmeHttp01.create(accountKey)
  *   val provisioner = AcmeProvisioner
  *     .start(
  *       AcmeConfig(
  *         List("api.example.com"),
  *         "ops@example.com",
  *         storePath = Path.of("/var/lib/acme"),
  *         keyStorePassword = "<choose-one>"
  *       ),
  *       responder
  *     )
  *     .assertSuccess
  *
  *   // port 80: serve the http-01 challenges
  *   HttpServer.create(HttpServerConfig.any.withPort(80), AcmeHttp01.challengeHandler(responder))
  *
  *   // the TLS server consumes the produced config
  *   HttpServer.create(HttpServerConfig.any.withTls(provisioner.tlsConfig), handler)
  * }}}
  *
  * Renewal: the daemon fiber checks immediately, then wakes on `renewalCheckInterval`. It uses the
  * RFC 9773 ARI schedule when the directory advertises `renewalInfo`, and falls back to two-thirds
  * of the leaf lifetime (or `renewBefore` before expiry, whichever is earlier). A renewal rewrites
  * the keystore and swaps the config returned by [[tlsConfig]]. Servers that already built their
  * SSLContext pick up the renewed material on their next start; live context swapping is left to
  * the operator for now.
  */
final class AcmeProvisioner private[acme] (
  val config: AcmeConfig,
  private[acme] val responder: AcmeHttp01,
  runtime: EruRuntime,
  now: () => Instant,
  random: () => Double
) {

  private val currentTlsConfig = new AtomicReference[Option[TlsConfig]](None)
  private val renewalFiber = new AtomicReference[Option[Fiber[?, ?]]](None)
  private val httpClientRef = new AtomicReference[Option[HttpClient]](None)
  private val keysRef = new AtomicReference[Option[(KeyPair, KeyPair)]](None)
  private val stopped = new AtomicBoolean(false)

  /** The current TLS configuration; ready as soon as [[AcmeProvisioner.start]] returns. */
  def tlsConfig: TlsConfig =
    currentTlsConfig.get().getOrElse(throw AcmeError.Storage("provisioning has not completed"))

  /** Stops the renewal loop and the underlying ACME HTTP client (idempotent). Issued material stays
    * on disk.
    */
  def stop(): Eru[Nothing, Unit] =
    Eru.effect {
      stopped.set(true)
      renewalFiber.getAndSet(None).foreach { fiber =>
        val cause = InterruptCause.ParentTerminated(FiberId.fresh(), Exit.Success(()))
        fiber.interrupt(cause).attempt.unsafeRunSync(): Unit
      }
      httpClientRef.getAndSet(None).foreach { client =>
        client.shutdown.attempt.unsafeRunSync(): Unit
      }
    }.attempt.map(_ => ())

  private[acme] def installTlsConfig(p12Path: Path): Unit =
    currentTlsConfig.set(
      Some(
        TlsConfig(
          keyStorePath = Some(p12Path.toString),
          keyStorePassword = Some(config.keyStorePassword)
        )
      )
    )

  private[acme] def setHttpClient(client: HttpClient): Unit = httpClientRef.set(Some(client))

  private[acme] def setKeys(accountKey: KeyPair, serverKey: KeyPair): Unit =
    keysRef.set(Some((accountKey, serverKey)))

  /** Runs one renewal check through the same path as the daemon loop. Used by tests. */
  private[acme] def runRenewalCheck(): Eru[AcmeError, Boolean] =
    (httpClientRef.get(), keysRef.get()) match {
      case (Some(client), Some((accountKey, serverKey))) =>
        val acmeClient = new AcmeClient(config, accountKey, responder, client)(using runtime)
        checkAndRenew(acmeClient, serverKey)
      case _ =>
        Eru.fail(AcmeError.Storage("renewal check requires the provisioner's HTTP client and keys"))
    }

  private[acme] def startRenewalLoop(
    accountKey: java.security.KeyPair,
    serverKey: java.security.KeyPair
  ): Eru[AcmeError, Unit] =
    httpClientRef.get() match {
      case None => Eru.fail(AcmeError.Storage("renewal loop requires the provisioner's HTTP client"))
      case Some(client) =>
        val acmeClient = new AcmeClient(config, accountKey, responder, client)(using runtime)
        val loop = renewalLoop(acmeClient, serverKey)
        runtime.forkDaemon(loop).map { fiber =>
          renewalFiber.set(Some(fiber))
          ()
        }
    }

  private def renewalLoop(client: AcmeClient, serverKey: java.security.KeyPair): Eru[Nothing, Unit] = {
    def step(): Eru[Nothing, Unit] =
      if stopped.get() then Eru.unit
      else
        checkAndRenew(client, serverKey).attempt.flatMap {
          // A renewal clears the schedule; re-check immediately so the new leaf gets an ARI query.
          case Result.Success(true) => step()
          case Result.Success(false) =>
            runtime.sleep(config.renewalCheckInterval).flatMap(_ => step())
          case Result.Failure(_) =>
            runtime.sleep(config.renewalCheckInterval).flatMap(_ => step())
        }
    step()
  }

  /** Re-issues when the leaf reaches its persisted or C1 renewal point. */
  private def checkAndRenew(client: AcmeClient, serverKey: java.security.KeyPair): Eru[AcmeError, Boolean] =
    storedChainPem match {
      case None => Eru.succeed(false)
      case Some(pemPath) =>
        Eru
          .effect(KeystoreWriter.leafValidity(Files.readString(pemPath)))
          .mapError {
            case err: AcmeError => err
            case e => AcmeError.Storage(e.getMessage)
          }
          .flatMap {
            case Left(_) => renew(client, serverKey)
            case Right((notBefore, notAfter)) =>
              val at = now()
              val renewalPath = AcmeProvisioner.renewalAtPath(config)
              val nextCheckPath = AcmeProvisioner.ariNextCheckPath(config)
              val stored = AcmeProvisioner.readInstant(renewalPath)
              val fallback =
                AcmeProvisioner.effectiveRenewalAt(stored, notBefore, notAfter, config.renewBefore)
              val nextCheck = AcmeProvisioner.readInstant(nextCheckPath)

              for {
                _ <- AcmeProvisioner.writeInstant(renewalPath, fallback)
                selected <-
                  if nextCheck.exists(check => at.isBefore(check)) then Eru.succeed(None)
                  else queryAri(client, pemPath, notBefore, notAfter, renewalPath, nextCheckPath, at)
                renewalAt = selected.getOrElse(fallback)
                renewed <-
                  if !at.isBefore(renewalAt) then renew(client, serverKey)
                  else Eru.succeed(false)
              } yield renewed
          }
    }

  private def queryAri(
    client: AcmeClient,
    pemPath: Path,
    notBefore: Instant,
    notAfter: Instant,
    renewalPath: Path,
    nextCheckPath: Path,
    at: Instant
  ): Eru[AcmeError, Option[Instant]] =
    Eru
      .effect(Pem.decodeChain(Files.readString(pemPath)))
      .mapError {
        case err: AcmeError => err
        case e => AcmeError.Storage(e.getMessage)
      }
      .flatMap {
        case Right(leaf :: _) =>
          client.renewalWindow(leaf, at).flatMap {
            case Some(info) =>
              val selected = Ari.select(info.window, random())
              // One line per query, so a skipped tick never repeats it.
              val logExplanation = info.explanationUrl match {
                case Some(url) => log(s"ARI explanation: $url")
                case None => Eru.unit
              }
              logExplanation.flatMap { _ =>
                if selected.isBefore(notBefore) || selected.isAfter(notAfter) then {
                  log("ARI selected an instant outside the leaf window; keeping the C1 fallback").flatMap { _ =>
                    AcmeProvisioner.writeInstant(nextCheckPath, at.plus(Duration.ofHours(6))).map(_ => None)
                  }
                } else {
                  for {
                    _ <- AcmeProvisioner.writeInstant(renewalPath, selected)
                    _ <- AcmeProvisioner.writeInstant(nextCheckPath, at.plus(info.retryAfter))
                  } yield Some(selected)
                }
              }
            case None =>
              log("ARI unavailable; keeping the C1 fallback").flatMap { _ =>
                AcmeProvisioner.writeInstant(nextCheckPath, at.plus(Duration.ofHours(6))).map(_ => None)
              }
          }
        case _ =>
          log("stored leaf chain could not be read for ARI; keeping the C1 fallback").flatMap { _ =>
            AcmeProvisioner.writeInstant(nextCheckPath, at.plus(Duration.ofHours(6))).map(_ => None)
          }
      }

  private def renew(client: AcmeClient, serverKey: java.security.KeyPair): Eru[AcmeError, Boolean] =
    for {
      replaces <- predecessorCertId
      cert <- client.issue(serverKey, replaces)
      p12Path <- KeystoreWriter.persist(config.storePath, cert, config.keyStorePassword).erum
      _ <- Eru.effect(installTlsConfig(p12Path)).mapError(e => AcmeError.Storage(e.getMessage))
      _ <- AcmeProvisioner.clearSchedule(config)
    } yield true

  private def predecessorCertId: Eru[AcmeError, Option[String]] =
    storedChainPem match {
      case None => Eru.succeed(None)
      case Some(pemPath) =>
        Eru.effect {
          Pem.decodeChain(Files.readString(pemPath)) match {
            case Right(leaf :: _) => Ari.certId(leaf)
            case _ => None
          }
        }.mapError(e => AcmeError.Storage(e.getMessage))
    }

  private def log(message: String): Eru[Nothing, Unit] =
    Eru.effectTotal(System.err.println(s"[eru-http][acme] $message"))

  private def storedChainPem: Option[Path] = {
    val pem = AcmeProvisioner.primaryDirectory(config).resolve("cert.pem")
    if Files.exists(pem) then Some(pem) else None
  }

}

object AcmeProvisioner {

  /** Renewal point: two-thirds of the leaf lifetime, but no later than `notAfter - renewBefore`.
    *
    * The duration floor can only move renewal earlier. On a 90-day certificate both rules give day
    * 60; on a 45-day certificate the two-thirds rule gives day 30 instead of day 15.
    */
  private[acme] def renewAt(
    notBefore: Instant,
    notAfter: Instant,
    renewBefore: Duration
  ): Instant = {
    val lifetime = Duration.between(notBefore, notAfter)
    val twoThirds = notBefore.plus(lifetime.multipliedBy(2).dividedBy(3))
    val floor = notAfter.minus(renewBefore)
    if twoThirds.isBefore(floor) then twoThirds else floor
  }

  /** True when `now` has reached the leaf's renewal point. */
  private[acme] def shouldRenew(
    notBefore: Instant,
    notAfter: Instant,
    renewBefore: Duration,
    now: Instant
  ): Boolean =
    !now.isBefore(renewAt(notBefore, notAfter, renewBefore))

  private[acme] def primaryDirectory(config: AcmeConfig): Path =
    config.storePath.resolve(config.domains.headOption.getOrElse("server"))

  private[acme] def renewalAtPath(config: AcmeConfig): Path =
    primaryDirectory(config).resolve("renewal-at")

  private[acme] def ariNextCheckPath(config: AcmeConfig): Path =
    primaryDirectory(config).resolve("ari-next-check")

  private[acme] def readInstant(path: Path): Option[Instant] =
    if Files.exists(path) then Try(Instant.parse(Files.readString(path).trim)).toOption else None

  private[acme] def writeInstant(path: Path, instant: Instant): Eru[AcmeError, Unit] =
    Eru.effect {
      Files.createDirectories(path.getParent)
      Files.writeString(path, instant.toString)
      ()
    }.mapError(e => AcmeError.Storage(s"cannot persist ${path.getFileName}: ${e.getMessage}"))

  private[acme] def clearSchedule(config: AcmeConfig): Eru[AcmeError, Unit] =
    Eru.effect {
      Files.deleteIfExists(renewalAtPath(config))
      Files.deleteIfExists(ariNextCheckPath(config))
      ()
    }.mapError(e => AcmeError.Storage(s"cannot clear the renewal schedule: ${e.getMessage}"))

  /** Uses a stored renewal instant only when it lies inside the leaf's validity window. */
  private[acme] def effectiveRenewalAt(
    stored: Option[Instant],
    notBefore: Instant,
    notAfter: Instant,
    renewBefore: Duration
  ): Instant =
    stored
      .filter(at => !at.isBefore(notBefore) && !at.isAfter(notAfter))
      .getOrElse(renewAt(notBefore, notAfter, renewBefore))

  /** Provisions (or loads) certificates and starts the renewal loop.
    *
    * When a previously-issued certificate is before its renewal point, the stored keystore is
    * reused without any network traffic; otherwise a full issuance runs. Either way the returned
    * provisioner exposes a ready [[AcmeProvisioner.tlsConfig]].
    */
  def start(config: AcmeConfig, responder: AcmeHttp01)(using runtime: EruRuntime): Eru[AcmeError, AcmeProvisioner] =
    startWith(config, responder, () => Instant.now(), () => scala.util.Random.nextDouble())

  private[acme] def startWith(
    config: AcmeConfig,
    responder: AcmeHttp01,
    now: () => Instant,
    random: () => Double,
    startLoop: Boolean = true
  )(using runtime: EruRuntime): Eru[AcmeError, AcmeProvisioner] =
    for {
      _ <- Eru
        .effect(SecureFiles.createDirectories(config.storePath))
        .mapError(e => AcmeError.Storage(s"cannot create store path: ${e.getMessage}"))
      accountKey <- AcmeClient.loadOrCreateKey(config.storePath.resolve("account-key.pem"), "ACME account key")
      serverKey <- AcmeClient.loadOrCreateKey(config.storePath.resolve("server-key.pem"), "certificate key")
      provisioner = new AcmeProvisioner(config, responder, runtime, now, random)
      _ = provisioner.setKeys(accountKey, serverKey)
      client <- HttpClient
        .create(net.ghoula.eru.http.client.HttpClientConfig.default)
        .mapError(e => AcmeError.Protocol(e.message))
      _ <- Eru.effect(provisioner.setHttpClient(client)).mapError(e => AcmeError.Storage(e.getMessage))
      reused <- loadReusable(config, now())
      _ <- reused match {
        case Some(p12Path) => install(provisioner, p12Path)
        case None =>
          for {
            cert <- new AcmeClient(config, accountKey, responder, client)(using runtime).issue(serverKey)
            p12Path <- KeystoreWriter.persist(config.storePath, cert, config.keyStorePassword).erum
            _ <- install(provisioner, p12Path)
          } yield ()
      }
      _ <-
        if startLoop then provisioner.startRenewalLoop(accountKey, serverKey)
        else Eru.unit
    } yield provisioner

  private def install(provisioner: AcmeProvisioner, p12Path: Path): Eru[AcmeError, Path] =
    Eru.effect {
      provisioner.installTlsConfig(p12Path)
      p12Path
    }.mapError(e => AcmeError.Storage(e.getMessage))

  /** Loads the stored keystore if the leaf is before its persisted or C1 renewal point. */
  private def loadReusable(config: AcmeConfig, at: Instant): Eru[AcmeError, Option[Path]] = {
    val dir = primaryDirectory(config)
    val pem = dir.resolve("cert.pem")
    val p12 = dir.resolve(s"${config.domains.headOption.getOrElse("server")}.p12")
    Eru.effect {
      if Files.exists(pem) && Files.exists(p12) then
        KeystoreWriter.leafValidity(Files.readString(pem)) match {
          case Right((notBefore, notAfter)) =>
            val stored = readInstant(renewalAtPath(config))
            val effective = effectiveRenewalAt(stored, notBefore, notAfter, config.renewBefore)
            if at.isBefore(effective) then Some(p12) else None
          case _ => None
        }
      else None
    }.mapError(e => AcmeError.Storage(e.getMessage))
  }

}
