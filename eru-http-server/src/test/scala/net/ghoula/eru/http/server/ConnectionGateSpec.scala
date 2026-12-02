package net.ghoula.eru.http.server

import munit.FunSuite

import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.Socket
import java.util.logging.Handler
import java.util.logging.Level
import java.util.logging.LogRecord
import java.util.logging.Logger
import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.util.Try

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.prelude.*

import TestHelpers.*

/** How the bounded connection gate reports a failure.
  *
  * `NativeHttpServer.gateWithBound` runs `gateConnection` under Eru `.timeout` and converts the
  * result with `.attempt`: a failure becomes `ConnectionGate.Rejected` after the socket is closed.
  * `gateConnection` narrows its error to `HttpError` with `mapError` before the timeout, so the
  * error type at the timeout boundary is not `Throwable`.
  *
  * That matters across the bump. eru 1.0.0-alpha.5 delivered a `Throwable`-typed failure racing a
  * timeout as a defect, which `.attempt` does not catch; eru 1.0.0-alpha.8 delivers the raced
  * `Throwable` through the error channel (#59). Because the gate narrows first, its failure was
  * already typed under alpha.5; the fix changes the `Throwable`-typed shape that `wrapWithTLS` used
  * to rely on the `Either` capture for.
  *
  * `gateWithBound` is private and `gateConnection` is total on wire input: a malformed PROXY
  * preamble is `ParseResult.Invalid`, which the gate turns into `Rejected`, not a failure. The
  * first half of this test therefore pins the exact composition `gateWithBound` uses (a non-pure
  * effect that fails under `.timeout(...).attempt`, mapped to `HttpError`) to show the failure
  * shape; the second half drives the wire path to show the rejection is contained and the acceptor
  * keeps serving.
  */
class ConnectionGateSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  override def afterAll(): Unit = {
    Try(EruRuntime.shared.cleanup()): Unit
    super.afterAll()
  }

  private val handler: RequestHandler = _ => Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Text("ok")))

  private val signature = Array(0x0d, 0x0a, 0x0d, 0x0a, 0x00, 0x0d, 0x0a, 0x51, 0x55, 0x49, 0x54, 0x0a).map(_.toByte)

  private def buildPreamble(dstPort: Int): Array[Byte] = {
    val versionCommand = 0x21.toByte
    val familyProto = 0x11.toByte
    val payload = new Array[Byte](12)
    val src = Array[Byte](127, 0, 0, 1)
    System.arraycopy(src, 0, payload, 0, 4)
    System.arraycopy(src, 0, payload, 4, 4)
    payload(8) = 0
    payload(9) = 1
    payload(10) = ((dstPort >>> 8) & 0xff).toByte
    payload(11) = (dstPort & 0xff).toByte

    val out = new Array[Byte](16 + payload.length)
    System.arraycopy(signature, 0, out, 0, 12)
    out(12) = versionCommand
    out(13) = familyProto
    out(14) = ((payload.length >>> 8) & 0xff).toByte
    out(15) = (payload.length & 0xff).toByte
    System.arraycopy(payload, 0, out, 16, payload.length)
    out
  }

  private def readStatusLine(s: Socket): Option[Int] = Try {
    val in = new BufferedReader(new InputStreamReader(s.getInputStream))
    Option(in.readLine()).map(_.split(" ", 3)(1).toInt)
  }.toOption.flatten

  /** Collects the records a JUL logger publishes; the logger calls `publish` synchronously. */
  private final class CapturingHandler extends Handler {
    private val captured = new java.util.concurrent.ConcurrentLinkedQueue[LogRecord]()
    override def publish(record: LogRecord): Unit = { captured.add(record); () }
    override def flush(): Unit = ()
    override def close(): Unit = ()
    def records: List[LogRecord] = captured.iterator().asScala.toList
  }

  test("gateWithBound - a timed gate failure is a typed HttpError and the acceptor keeps serving") {
    // The gate's failure shape: the composition gateWithBound uses. gateConnection's mapError makes
    // the error HttpError rather than Throwable, so `.attempt` observes the failure on both alpha.5
    // and alpha.8. This pins that the failure arrives typed rather than as an escaping defect.
    val failingGate: Eru[HttpError, Unit] =
      Eru
        .effect[Unit](throw new IllegalStateException("gate exploded"))
        .mapError(e => HttpError.NetworkError(s"Connection gate error: ${e.getMessage}", Some(e)))

    failingGate.timeout(java.time.Duration.ofSeconds(1)).attempt.unsafeRunSync() match {
      case Result.Failure(HttpError.NetworkError(message, Some(_: IllegalStateException))) =>
        assertEquals(message, "Connection gate error: gate exploded")
      case other =>
        fail(s"expected a typed HttpError from the timed gate, got: $other")
    }

    val events = scala.collection.mutable.ListBuffer.empty[EruObserver.EruEvent]
    val observer = new EruObserver {
      def onEvent(event: EruObserver.EruEvent): Unit =
        events.synchronized { events += event; () }
    }

    val config = HttpServerConfig.localhost
      .withPort(0)
      .withProxyProtocolMode(ProxyProtocolMode.Required)
      .copy(
        acceptorThreads = 1,
        proxyHandshakeTimeout = 250.millis,
        serverObserver = Some(observer)
      )

    val server = HttpServer.create(config, handler).assertSuccess
    val address = server.start.assertSuccess

    try {
      // A peer that sends the 12-byte signature and then stalls keeps the gate's read blocked
      // until proxyHandshakeTimeout fires. The failure is contained as Rejected and the server
      // closes the socket.
      val stalled = new Socket(address.host, address.port)
      try {
        stalled.getOutputStream.write(signature)
        stalled.getOutputStream.flush()
        stalled.setSoTimeout(5000)
        val outcome = Try(stalled.getInputStream.read())
        assert(
          outcome.isFailure || outcome.toOption.contains(-1),
          s"stalled gate socket was not closed by the server: $outcome"
        )
      } finally Try(stalled.close()): Unit

      // The acceptor is still serving: a well-formed peer completes a request after the rejection.
      val good = new Socket(address.host, address.port)
      good.setSoTimeout(3000)
      try {
        good.getOutputStream.write(buildPreamble(address.port))
        good.getOutputStream.write("GET / HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n".getBytes)
        good.getOutputStream.flush()
        assertEquals(readStatusLine(good), Some(200), "acceptor stopped serving after a gate rejection")
      } finally Try(good.close()): Unit

      // No defect reached the accept-loop fiber: the failure stayed on the error channel and was
      // consumed by gateWithBound's `.attempt`.
      val exits = events.synchronized(events.toList).collect { case e: EruObserver.EruEvent.FiberCompleted =>
        e.exit
      }
      assert(
        !exits.exists {
          case Exit.Die(_) => true
          case _ => false
        },
        s"a defect escaped the connection gate: $exits"
      )
    } finally server.shutdown.assertSuccess
  }

  test("gateWithBound - a gate failure logs exactly one warning") {
    val logger = Logger.getLogger("net.ghoula.eru.http.server.NativeHttpServer")
    val capture = new CapturingHandler
    logger.addHandler(capture)

    val config = HttpServerConfig.localhost
      .withPort(0)
      .withProxyProtocolMode(ProxyProtocolMode.Required)
      .copy(acceptorThreads = 1, proxyHandshakeTimeout = 250.millis)

    val server = HttpServer.create(config, handler).assertSuccess
    val address = server.start.assertSuccess

    try {
      val stalled = new Socket(address.host, address.port)
      try {
        stalled.getOutputStream.write(signature)
        stalled.getOutputStream.flush()
        stalled.setSoTimeout(5000)
        val outcome = Try(stalled.getInputStream.read())
        assert(
          outcome.isFailure || outcome.toOption.contains(-1),
          s"stalled gate socket was not closed by the server: $outcome"
        )
      } finally Try(stalled.close()): Unit

      // The gate logs before it closes the socket, so the client observing the close means the
      // record has been published.
      val warnings = capture.records.filter { record =>
        record.getLevel == Level.WARNING && Option(record.getMessage).exists(_.startsWith("Connection gate failed: "))
      }
      assertEquals(warnings.size, 1, s"expected exactly one gate warning, got: ${warnings.map(_.getMessage)}")
      assert(
        warnings.head.getMessage.startsWith("Connection gate failed: java.util.concurrent.TimeoutException"),
        warnings.head.getMessage
      )
      assert(
        Option(warnings.head.getThrown).isEmpty,
        "the throwable must be logged at DEBUG, not WARNING"
      )
    } finally {
      logger.removeHandler(capture)
      server.shutdown.assertSuccess
    }
  }
}
