package net.ghoula.eru.http

import munit.FunSuite

/** Runtime capability probe and its warning text. */
class TlsCapabilitiesSpec extends FunSuite {

  test("hybridKeyExchange is true on the pinned runtime") {
    assert(
      TlsCapabilities.hybridKeyExchange,
      "X25519MLKEM768 must be available; requires JDK 25.0.5 or later (JDK-8314323)"
    )
  }

  test("runtimeVersion is non-empty") {
    assert(TlsCapabilities.runtimeVersion.nonEmpty)
  }

  test("missingHybridWarning names the version and the requirement") {
    val text = TlsCapabilities.missingHybridWarning("25.0.4+7-LTS")
    assert(text.contains("25.0.4+7-LTS"), text)
    assert(text.contains("JDK 25.0.5"), text)
    assert(text.contains("X25519MLKEM768"), text)
  }

  test("creating a context on the pinned runtime emits no hybrid warning") {
    val logger = java.util.logging.Logger.getLogger("net.ghoula.eru.http.SSLContextFactory")
    val records = new java.util.concurrent.CopyOnWriteArrayList[java.util.logging.LogRecord]()
    val handler = new java.util.logging.Handler {
      override def publish(record: java.util.logging.LogRecord): Unit = records.add(record): Unit
      override def flush(): Unit = ()
      override def close(): Unit = ()
    }
    logger.addHandler(handler)
    try {
      SSLContextFactory.createClientContext(TlsConfig.tls13Only)
      assert(records.isEmpty, s"no warning expected on the pinned runtime, got: $records")
    } finally logger.removeHandler(handler)
  }
}
