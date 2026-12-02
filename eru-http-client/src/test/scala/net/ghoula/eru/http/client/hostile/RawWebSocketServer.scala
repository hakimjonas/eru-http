package net.ghoula.eru.http.client.hostile

import java.io.{ByteArrayOutputStream, InputStream}
import java.net.{InetAddress, ServerSocket, Socket}
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Base64

/** A raw WebSocket server for client adversarial tests.
  *
  * Accepts one connection, completes the RFC 6455 opening handshake, then runs the test's frame
  * script and closes. Server-to-client frames are unmasked, as the protocol requires.
  */
object RawWebSocketServer {

  private val Guid = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

  final class Connection private[RawWebSocketServer] (socket: Socket) {
    private val out = socket.getOutputStream

    def sendFrame(opcode: Int, payload: Array[Byte], fin: Boolean): Unit = {
      val bytes = new ByteArrayOutputStream()
      bytes.write(if fin then 0x80 | opcode else opcode)
      val length = payload.length
      if length < 126 then bytes.write(length)
      else if length <= 65535 then {
        bytes.write(126)
        bytes.write((length >>> 8) & 0xff)
        bytes.write(length & 0xff)
      } else {
        bytes.write(127)
        (7 to 0 by -1).foreach(shift => bytes.write(((length.toLong >>> (8 * shift)) & 0xff).toInt))
      }
      bytes.write(payload)
      out.write(bytes.toByteArray)
      out.flush()
    }

    def sendTextFragment(text: String, fin: Boolean): Unit =
      sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8), fin)

    def sendContinuation(text: String, fin: Boolean): Unit =
      sendFrame(0x0, text.getBytes(StandardCharsets.UTF_8), fin)

    /** A deliberately masked server-to-client text frame (a protocol violation). */
    def sendMaskedText(text: String): Unit = {
      val payload = text.getBytes(StandardCharsets.UTF_8)
      val key = Array[Byte](1, 2, 3, 4)
      val masked = payload.indices.map(i => (payload(i) ^ key(i % 4)).toByte).toArray
      val bytes = new ByteArrayOutputStream()
      bytes.write(0x81)
      bytes.write(0x80 | payload.length)
      bytes.write(key, 0, key.length)
      bytes.write(masked, 0, masked.length)
      out.write(bytes.toByteArray)
      out.flush()
    }
  }

  def withServer[A](script: Connection => Unit)(client: Int => A): A = {
    val server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port = server.getLocalPort
    @volatile var serverError: Option[Throwable] = None

    val serverThread = new Thread(() => {
      try {
        val socket = server.accept()
        socket.setSoTimeout(5000)
        try {
          val request = readUntilHeadersEnd(socket.getInputStream)
          val key = request
            .split("\r\n")
            .find(_.toLowerCase.startsWith("sec-websocket-key:"))
            .map(_.substring("sec-websocket-key:".length).trim)
            .getOrElse(throw new IllegalStateException("upgrade request carried no Sec-WebSocket-Key"))

          val digest = MessageDigest.getInstance("SHA-1").digest((key + Guid).getBytes(StandardCharsets.UTF_8))
          val accept = Base64.getEncoder.encodeToString(digest)
          val response =
            "HTTP/1.1 101 Switching Protocols\r\n" +
              "Upgrade: websocket\r\n" +
              "Connection: Upgrade\r\n" +
              s"Sec-WebSocket-Accept: $accept\r\n\r\n"
          socket.getOutputStream.write(response.getBytes(StandardCharsets.ISO_8859_1))
          socket.getOutputStream.flush()

          script(new Connection(socket))
        } finally socket.close()
      } catch {
        case error: Throwable => serverError = Some(error)
      }
    })
    serverThread.setDaemon(true)
    serverThread.start()

    val result =
      try client(port)
      finally {
        server.close()
        serverThread.join(5000)
      }

    serverError.foreach(error => throw error)
    result
  }

  private def readUntilHeadersEnd(in: InputStream): String = {
    val buffer = new ByteArrayOutputStream()
    var matched = 0
    val limit = 64 * 1024

    while matched < 4 && buffer.size() < limit do {
      val next = in.read()
      if next < 0 then throw new java.io.EOFException("client closed during the upgrade request")
      buffer.write(next)
      matched = (matched, next) match {
        case (0, 13) => 1
        case (1, 10) => 2
        case (2, 13) => 3
        case (3, 10) => 4
        case (_, 13) => 1
        case _ => 0
      }
    }

    if matched < 4 then throw new IllegalStateException("upgrade request exceeded the test limit")
    buffer.toString(StandardCharsets.ISO_8859_1.name())
  }
}
