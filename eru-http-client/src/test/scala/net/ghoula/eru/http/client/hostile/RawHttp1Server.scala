package net.ghoula.eru.http.client.hostile

import java.io.{ByteArrayOutputStream, InputStream}
import java.net.{InetAddress, ServerSocket, Socket}

/** A raw HTTP/1.1 server for client adversarial tests.
  *
  * Accepts one connection, reads one request (headers only; these cases send GET), then runs the
  * test's responder and closes. The responder writes bytes directly, so the tests control status
  * lines, framing headers, and trailing garbage exactly.
  */
object RawHttp1Server {

  final class Connection private[RawHttp1Server] (socket: Socket) {
    private val out = socket.getOutputStream

    def readRequest(): String = Connection.readUntilHeadersEnd(socket)

    def write(text: String): Unit = write(text.getBytes("ISO-8859-1"))

    def write(bytes: Array[Byte]): Unit = {
      out.write(bytes)
      out.flush()
    }
  }

  private object Connection {
    def readUntilHeadersEnd(socket: Socket): String = {
      val in: InputStream = socket.getInputStream
      val buffer = new ByteArrayOutputStream()
      var matched = 0
      val limit = 64 * 1024

      while matched < 4 && buffer.size() < limit do {
        val next = in.read()
        if next < 0 then throw new java.io.EOFException("client closed before sending headers")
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

      if matched < 4 then throw new IllegalStateException("request headers exceeded the test limit")
      buffer.toString("ISO-8859-1")
    }
  }

  /** Run the responder on the server side and hand the client the bound port. */
  def withServer[A](respond: Connection => Unit)(client: Int => A): A = {
    val server = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port = server.getLocalPort
    @volatile var serverError: Option[Throwable] = None

    val serverThread = new Thread(() => {
      try {
        val socket = server.accept()
        socket.setSoTimeout(5000)
        try {
          val connection = new Connection(socket)
          connection.readRequest(): Unit
          respond(connection)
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
}
