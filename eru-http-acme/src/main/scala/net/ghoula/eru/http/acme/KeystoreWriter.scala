package net.ghoula.eru.http.acme

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPair
import java.security.KeyStore
import java.security.cert.X509Certificate

/** POSIX-aware creation of private directories and key files.
  *
  * Mode 0700 for the directory and 0600 for key material where the file store supports POSIX
  * attributes; plain creation elsewhere.
  */
private[acme] object SecureFiles {

  private val DirectoryPermissions = PosixFilePermissions.fromString("rwx------")
  private val FilePermissions = PosixFilePermissions.fromString("rw-------")

  /** Nearest existing ancestor, so the file-store probe works before the directory is created. */
  private def existingAncestor(path: Path): Path = {
    def loop(current: Path): Path =
      if Files.exists(current) then current
      else Option(current.getParent).map(loop).getOrElse(current)
    loop(path)
  }

  private def supportsPosix(path: Path): Boolean =
    Files.getFileStore(existingAncestor(path)).supportsFileAttributeView("posix")

  /** Create `dir`, and any missing parents, with mode 0700 where POSIX attributes are available. */
  def createDirectories(dir: Path): Unit =
    if supportsPosix(dir) then {
      Files.createDirectories(dir, PosixFilePermissions.asFileAttribute(DirectoryPermissions)): Unit
      Files.setPosixFilePermissions(dir, DirectoryPermissions): Unit
    } else Files.createDirectories(dir): Unit

  /** Write a private key file with mode 0600 where POSIX attributes are available. */
  def writePrivateString(path: Path, content: String): Unit =
    writePrivate(path, content.getBytes(java.nio.charset.StandardCharsets.UTF_8))

  /** Write private key bytes with mode 0600 where POSIX attributes are available. */
  def writePrivateBytes(path: Path, content: Array[Byte]): Unit =
    writePrivate(path, content)

  private def writePrivate(path: Path, content: Array[Byte]): Unit =
    if supportsPosix(path) then {
      if Files.exists(path) then Files.setPosixFilePermissions(path, FilePermissions): Unit
      else Files.createFile(path, PosixFilePermissions.asFileAttribute(FilePermissions)): Unit
      Files.write(
        path,
        content,
        java.nio.file.StandardOpenOption.TRUNCATE_EXISTING,
        java.nio.file.StandardOpenOption.WRITE
      ): Unit
    } else {
      Files.write(path, content): Unit
    }
}

/** Builds and persists the PKCS12 keystore `TlsConfig` consumes.
  *
  * Eru servers take `keyStorePath` + `keyStorePassword`; this module therefore materializes the
  * issued chain plus the certificate key into a PKCS12 file (and, alongside it, PEM files for
  * observability and external tooling).
  */
object KeystoreWriter {

  /** One issued certificate: the chain (leaf first), the key that matches the leaf, and the leaf's
    * expiry.
    */
  final case class IssuedCert(
    domains: List[String],
    chain: List[X509Certificate],
    keyPair: KeyPair,
    notAfter: java.time.Instant
  ) derives CanEqual

  /** Builds a PKCS12 keystore containing `cert.chain` under alias `domains.head`, keyed by
    * `cert.keyPair`.
    */
  def buildPkcs12(cert: IssuedCert, password: String): Array[Byte] = {
    val keyStore = KeyStore.getInstance("PKCS12")
    // JDK API requirement: load(null, null) initializes an empty in-memory keystore.
    keyStore.load(null, null) // scalafix:ok DisableSyntax.null
    val alias = cert.domains.headOption.getOrElse("eru-http-acme")
    // Build the chain as the JDK's expected Array[Certificate] (arrays are invariant).
    val chainArray = new Array[java.security.cert.Certificate](cert.chain.size)
    cert.chain.zipWithIndex.foreach { case (certificate, index) => chainArray(index) = certificate }
    keyStore.setKeyEntry(
      alias,
      cert.keyPair.getPrivate,
      password.toCharArray,
      chainArray
    )
    val out = new java.io.ByteArrayOutputStream()
    keyStore.store(out, password.toCharArray)
    out.toByteArray
  }

  /** Persists the issued material under `storePath/<primary-domain>/`:
    *   - `<primary>.p12` — the keystore `TlsConfig` points at
    *   - `cert.pem` / `chain.pem` / `key.pem` — observability + external tooling
    *
    * Returns the keystore path.
    */
  def persist(storePath: Path, cert: IssuedCert, password: String): Either[AcmeError, Path] =
    scala.util.Try {
      val primary = cert.domains.headOption.getOrElse("server")
      val dir = storePath.resolve(primary)
      SecureFiles.createDirectories(dir)

      val p12Path = dir.resolve(s"$primary.p12")
      val p12 = buildPkcs12(cert, password)
      SecureFiles.writePrivateBytes(p12Path, p12)

      val chainPem = Pem.encodeChain(cert.chain) match {
        case Right(pem) => pem
        case Left(error) => throw error
      }
      val (keyPem, _) = Pem.encodeKeyPair(cert.keyPair)
      Files.writeString(dir.resolve("cert.pem"), chainPem)
      Files.writeString(dir.resolve("chain.pem"), chainPem)
      SecureFiles.writePrivateString(dir.resolve("key.pem"), keyPem)
      p12Path
    }.toEither.left.map {
      case err: AcmeError => err
      case e => AcmeError.Storage(s"cannot persist issued material: ${e.getMessage}")
    }

  /** Reads a persisted PEM certificate chain and returns the leaf's validity window. */
  def leafValidity(chainPem: String): Either[AcmeError, (java.time.Instant, java.time.Instant)] =
    Pem.decodeChain(chainPem).flatMap {
      case Nil => Left(AcmeError.Download("empty certificate chain"))
      case leaf :: _ => Right((leaf.getNotBefore.toInstant, leaf.getNotAfter.toInstant))
    }

  /** Reads a persisted PEM certificate chain and returns the leaf's expiry. */
  def leafExpiry(chainPem: String): Either[AcmeError, java.time.Instant] =
    leafValidity(chainPem).map(_._2)
}
