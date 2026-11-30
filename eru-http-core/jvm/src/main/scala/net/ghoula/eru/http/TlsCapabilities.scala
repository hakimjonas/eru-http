package net.ghoula.eru.http

import javax.net.ssl.SSLContext

/** Runtime TLS capabilities that depend on the JDK patch release.
  *
  * Consumers on JDK 25.0.0 through 25.0.4 can load the library but negotiate classical key exchange
  * only. `hybridKeyExchange` is the programmatic check; `SSLContextFactory` emits
  * [[missingHybridWarning]] once per JVM at WARNING when the capability is absent.
  */
object TlsCapabilities {

  /** True when the default TLS 1.3 engine offers the X25519MLKEM768 hybrid group.
    *
    * Evaluated once per JVM. JDK 25.0.5 enables the group by default (JDK-8314323, which implements
    * JEP 527); earlier 25.x releases do not offer it.
    */
  lazy val hybridKeyExchange: Boolean = {
    val context = SSLContext.getInstance("TLSv1.3")
    // scalafix:off DisableSyntax.null
    context.init(null, null, null)
    // scalafix:on DisableSyntax.null
    val groups = Option(context.createSSLEngine().getSSLParameters.getNamedGroups)
      .map(_.toList)
      .getOrElse(Nil)
    groups.exists(_.equalsIgnoreCase("x25519mlkem768"))
  }

  /** The running JDK's version string, for example `25.0.5+8-LTS`. */
  def runtimeVersion: String =
    Option(System.getProperty("java.runtime.version")).getOrElse("unknown")

  /** Warning text for a runtime that does not offer X25519MLKEM768.
    *
    * Pure function: the caller supplies the version string, so the text can be tested without an
    * older runtime.
    */
  def missingHybridWarning(version: String): String =
    s"Running JDK $version: X25519MLKEM768 is unavailable. TLS 1.3 uses classical key exchange only, " +
      "and the October 2026 JSSE and java.security fixes are absent. Requires JDK 25.0.5 or later."
}
