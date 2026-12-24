package net.ghoula.eru.http.client

import java.io.{InputStream, OutputStream}
import java.net.{InetAddress, InetSocketAddress, ServerSocket, Socket}
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger

/** Loopback TCP forwarder that routes each accepted connection to one of two backends by peeking
  * the first byte.
  *
  * A first byte of `0x16` (TLS handshake record) selects `tlsPort`; any other first byte selects
  * `plainPort`. The peeked byte is replayed to the chosen backend before the bidirectional pump
  * starts, so both backends see the exact byte stream the client sent.
  */
private[client] final class DualProtocolForwarder(plainPort: Int, tlsPort: Int) extends AutoCloseable {
  private val listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
  private val acceptedCount = new AtomicInteger(0)
  private val sockets = new ConcurrentLinkedQueue[Socket]()
  private val workers = new ConcurrentLinkedQueue[Thread]()
  @volatile private var running = true

  val port: Int = listener.getLocalPort

  private val acceptThread = new Thread(
    () => {
      while running do {
        try {
          val socket = listener.accept()
          acceptedCount.incrementAndGet()
          track(socket)
          socket.setTcpNoDelay(true)
          val worker = Thread.ofVirtual().start(() => handle(socket))
          workers.add(worker): Unit
        } catch {
          case _: Throwable if !running => ()
          case _: Throwable => ()
        }
      }
    },
    "dual-protocol-forwarder-accept"
  )
  acceptThread.setDaemon(true)
  acceptThread.start()

  def acceptedConnections: Int = acceptedCount.get()

  private def track(socket: Socket): Unit = {
    sockets.add(socket)
    if !running then closeQuietly(socket)
  }

  private def handle(client: Socket): Unit = {
    try {
      val clientInput = client.getInputStream
      val first = clientInput.read()
      if first >= 0 then {
        val targetPort = if first == 0x16 then tlsPort else plainPort
        val backend = new Socket()
        track(backend)
        backend.setTcpNoDelay(true)
        backend.connect(new InetSocketAddress("127.0.0.1", targetPort), 5000)
        val backendOutput = backend.getOutputStream
        backendOutput.write(first)
        backendOutput.flush()
        val clientToBackend = Thread.ofVirtual().start(() => pump(clientInput, backendOutput))
        val backendToClient = Thread.ofVirtual().start(() => pump(backend.getInputStream, client.getOutputStream))
        workers.add(clientToBackend): Unit
        workers.add(backendToClient): Unit
        try {
          clientToBackend.join()
          backendToClient.join()
        } catch {
          case _: InterruptedException => ()
        }
      }
    } catch {
      case _: Throwable => ()
    } finally closeQuietly(client)
  }

  private def pump(input: InputStream, output: OutputStream): Unit = {
    try {
      val buffer = new Array[Byte](8192)
      var read = input.read(buffer)
      while read >= 0 do {
        if read > 0 then {
          output.write(buffer, 0, read)
          output.flush()
        }
        read = input.read(buffer)
      }
    } catch {
      case _: Throwable => ()
    }
  }

  private def closeQuietly(socket: Socket): Unit = {
    try socket.close()
    catch { case _: Throwable => () }
  }

  override def close(): Unit = {
    running = false
    try listener.close()
    catch { case _: Throwable => () }
    sockets.forEach(closeQuietly)
    try acceptThread.join(500)
    catch { case _: Throwable => () }
    workers.forEach(worker => {
      try worker.join(500)
      catch { case _: Throwable => () }
    })
  }
}
