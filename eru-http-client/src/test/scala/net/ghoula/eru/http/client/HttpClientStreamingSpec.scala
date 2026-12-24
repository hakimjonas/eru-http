package net.ghoula.eru.http.client

import munit.{FunSuite, Location}

import java.io.{ByteArrayOutputStream, EOFException, IOException, OutputStream}
import java.net.{InetAddress, ServerSocket, Socket, SocketException, SocketTimeoutException}
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.Locale
import java.util.concurrent.atomic.{AtomicBoolean, AtomicInteger, AtomicReference}
import java.util.concurrent.{ConcurrentLinkedQueue, CountDownLatch, TimeUnit}
import scala.concurrent.duration.*

import net.ghoula.eru.*
import net.ghoula.eru.http.*
import net.ghoula.eru.http.client.TestHelpers.*
import net.ghoula.eru.http.server.{HttpServer, HttpServerConfig, RequestHandler}
import net.ghoula.eru.prelude.*

private[client] final case class RawRequest(
  method: String,
  target: String,
  headers: Map[String, String],
  body: Array[Byte]
) {
  def path: String = target.takeWhile(_ != '?')
  def header(name: String): Option[String] = headers.get(name.toLowerCase(Locale.ROOT))
  def bodyText: String = new String(body, StandardCharsets.UTF_8)
}

private[client] final class RawExchange(private val socket: Socket) {
  private val input = socket.getInputStream
  private val output: OutputStream = socket.getOutputStream
  private var closeAfterResponse: Boolean = false
  private var peerClosed: Boolean = false

  def setCloseAfterResponse(value: Boolean): Unit = closeAfterResponse = value
  def shouldCloseAfterResponse: Boolean = closeAfterResponse

  def readRequest(): RawRequest = {
    val rawHeaders = readUntilHeadersEnd()
    val lines = rawHeaders.split("\r\n").toList.filter(_.nonEmpty)
    val requestLine = lines.headOption.getOrElse(throw new IOException("empty request"))
    val parts = requestLine.split(" ", 3)
    if parts.length < 2 then throw new IOException(s"invalid request line: $requestLine")
    val headers = lines.tail.flatMap { line =>
      val colon = line.indexOf(':')
      if colon <= 0 then None
      else Some(line.substring(0, colon).trim.toLowerCase(Locale.ROOT) -> line.substring(colon + 1).trim)
    }.toMap
    val contentLength = headers.get("content-length").flatMap(_.toIntOption).getOrElse(0)
    val body = new Array[Byte](contentLength)
    var offset = 0
    while offset < contentLength do {
      val read = input.read(body, offset, contentLength - offset)
      if read < 0 then throw new EOFException("client closed before request body completed")
      offset += read
    }
    RawRequest(parts(0), parts(1), headers, body)
  }

  private def readUntilHeadersEnd(): String = {
    val buffer = new ByteArrayOutputStream()
    var matched = 0
    val limit = 64 * 1024
    var done = false
    while !done && buffer.size() < limit do {
      val next = input.read()
      if next < 0 then throw new EOFException("client closed before request headers")
      buffer.write(next)
      matched = (matched, next) match {
        case (0, 13) => 1
        case (1, 10) => 2
        case (2, 13) => 3
        case (3, 10) => 4
        case (_, 13) => 1
        case _ => 0
      }
      if matched == 4 then done = true
    }
    if !done then throw new IOException("request headers exceeded test limit")
    buffer.toString(StandardCharsets.ISO_8859_1)
  }

  def write(text: String): Unit = writeBytes(text.getBytes(StandardCharsets.ISO_8859_1))

  def writeBytes(bytes: Array[Byte]): Unit = {
    if !peerClosed then {
      try {
        output.write(bytes)
        output.flush()
      } catch {
        case error: IOException if RawExchange.isPeerCloseWrite(error) =>
          peerClosed = true
      }
    }
  }

  def writeChunk(text: String): Unit = writeChunkBytes(text.getBytes(StandardCharsets.UTF_8))

  def writeChunkBytes(bytes: Array[Byte]): Unit = {
    if !peerClosed then {
      val prefix = s"${Integer.toHexString(bytes.length)}\r\n".getBytes(StandardCharsets.ISO_8859_1)
      val suffix = "\r\n".getBytes(StandardCharsets.ISO_8859_1)
      val frame = new Array[Byte](prefix.length + bytes.length + suffix.length)
      System.arraycopy(prefix, 0, frame, 0, prefix.length)
      System.arraycopy(bytes, 0, frame, prefix.length, bytes.length)
      System.arraycopy(suffix, 0, frame, prefix.length + bytes.length, suffix.length)
      writeBytes(frame)
    }
  }

  def finishChunks(): Unit = write("0\r\n\r\n")

  def awaitClientClose(timeoutMillis: Int): Boolean = {
    if peerClosed then true
    else {
      val previousTimeout = socket.getSoTimeout
      socket.setSoTimeout(timeoutMillis)
      try {
        val buffer = new Array[Byte](64)
        var closed = false
        var done = false
        while !done do {
          val read =
            try input.read(buffer)
            catch {
              case _: SocketTimeoutException => -2
              case _: IOException => -1
            }
          if read == -1 then {
            closed = true
            done = true
          } else if read < 0 then {
            done = true
          }
        }
        closed
      } finally {
        try socket.setSoTimeout(previousTimeout)
        catch { case _: Throwable => () }
      }
    }
  }
}

private[client] object RawExchange {
  def isPeerCloseWrite(error: IOException): Boolean = {
    def messageOf(throwable: Throwable): String =
      Option(throwable.getMessage).getOrElse("").toLowerCase(Locale.ROOT)
    def matches(message: String): Boolean =
      message.contains("broken pipe") ||
        message.contains("connection reset") ||
        message.contains("connection aborted") ||
        message.contains("socket closed") ||
        message.contains("closed by interrupt") ||
        message.contains("forcibly closed")
    error match {
      case _: SocketException => matches(messageOf(error))
      case _: IOException =>
        matches(messageOf(error)) || Option(error.getCause).exists(cause => matches(messageOf(cause)))
    }
  }
}

private[client] final class RawServer(handler: (RawRequest, RawExchange) => Unit) extends AutoCloseable {
  private val listener = new ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
  private val acceptedCount = new AtomicInteger(0)
  private val requestCount = new AtomicInteger(0)
  private val sockets = new ConcurrentLinkedQueue[Socket]()
  private val workers = new ConcurrentLinkedQueue[Thread]()
  private val serverErrors = new ConcurrentLinkedQueue[Throwable]()
  @volatile private var running = true

  val port: Int = listener.getLocalPort

  private val acceptThread = new Thread(
    () => {
      while running do {
        try {
          val socket = listener.accept()
          acceptedCount.incrementAndGet()
          sockets.add(socket)
          socket.setTcpNoDelay(true)
          val worker = Thread.ofVirtual().start(() => serve(socket))
          workers.add(worker): Unit
        } catch {
          case _: Throwable if !running => ()
          case error: Throwable => serverErrors.add(error): Unit
        }
      }
    },
    "raw-streaming-server-accept"
  )
  acceptThread.setDaemon(true)
  acceptThread.start()

  def connections: Int = acceptedCount.get()
  def requests: Int = requestCount.get()

  private def serve(socket: Socket): Unit = {
    val exchange = new RawExchange(socket)
    try {
      var open = true
      while open && running && !socket.isClosed do {
        val request =
          try {
            val parsed = exchange.readRequest()
            requestCount.incrementAndGet()
            Some(parsed)
          } catch {
            case _: EOFException | _: SocketException | _: SocketTimeoutException => None
          }
        request match {
          case Some(req) =>
            exchange.setCloseAfterResponse(false)
            handler(req, exchange)
            val shouldClose =
              exchange.shouldCloseAfterResponse || req.header("connection").exists(_.equalsIgnoreCase("close"))
            if shouldClose then open = false
          case None =>
            open = false
        }
      }
    } catch {
      case error: IOException if RawExchange.isPeerCloseWrite(error) => ()
      case error: Throwable if running && !socket.isClosed => serverErrors.add(error): Unit
      case _: Throwable => ()
    } finally {
      try socket.close()
      catch { case _: Throwable => () }
    }
  }

  def assertHealthy(): Unit = {
    Option(serverErrors.poll()).foreach(error => throw new RuntimeException("Raw server handler failed", error))
  }

  override def close(): Unit = {
    running = false
    try listener.close()
    catch { case _: Throwable => () }
    sockets.forEach(socket => {
      try socket.close()
      catch { case _: Throwable => () }
    })
    workers.forEach(worker => {
      try worker.join(500)
      catch { case _: Throwable => () }
    })
    try acceptThread.join(1000)
    catch { case _: Throwable => () }
  }
}

class HttpClientStreamingSpec extends FunSuite {

  given runtime: EruRuntime = EruRuntime.shared

  private val (keystorePath, keystorePassword) = {
    val generated = net.ghoula.eru.http.TestKeystores.generateSelfSignedKeystore()
    sys.addShutdownHook { Files.deleteIfExists(generated._1): Unit }
    generated
  }

  override def afterAll(): Unit = {
    try EruRuntime.shared.cleanup()
    catch { case _: Exception => () }
    Files.deleteIfExists(keystorePath): Unit
    super.afterAll()
  }

  private def parseUri(url: String): Eru[HttpError, Uri] =
    Uri
      .parse(url)
      .mapError(error => HttpError.InvalidRequest(InvalidRequest(s"Invalid URI: ${error.reason}", error.rfc)))

  private def uri(url: String): Uri = parseUri(url).assertSuccess

  private def withRawServer[A](handler: (RawRequest, RawExchange) => Unit)(use: RawServer => A): A = {
    val server = new RawServer(handler)
    try {
      val result = use(server)
      server.assertHealthy()
      result
    } finally server.close()
  }

  private def runGuarded[A](config: HttpClientConfig)(use: HttpClient => Eru[HttpError, A]): Either[String, A] =
    HttpClient
      .scoped(config)(use)
      .timeout(java.time.Duration.ofSeconds(5))
      .attempt
      .unsafeRunSync() match {
      case Result.Success(value) => Right(value)
      case Result.Failure(error) => Left(String.valueOf(error))
    }

  private def awaitSuccess[A](result: Either[String, A])(using Location): A = result match {
    case Right(value) => value
    case Left(error) => fail(s"Expected success but got: $error")
  }

  private def expectFailure[A](outcome: Result[HttpError, A])(using Location): HttpError = outcome match {
    case Result.Failure(error) => error
    case Result.Success(value) => fail(s"Expected failure but got: $value")
  }

  private def expectSuccess[A](outcome: Result[HttpError, A])(using Location): A = outcome match {
    case Result.Success(value) => value
    case Result.Failure(error) => fail(s"Expected success but got: $error")
  }

  private def isProtocolError(error: HttpError): Boolean = error match {
    case _: HttpError.ProtocolError => true
    case _ => false
  }

  private def isInvalidRequest(error: HttpError): Boolean = error match {
    case _: HttpError.InvalidRequest => true
    case _ => false
  }

  private def isBodyEncodeError(error: HttpError): Boolean = error match {
    case _: HttpError.BodyEncodeError => true
    case _ => false
  }

  private def isTimeoutError(error: HttpError): Boolean = error match {
    case _: HttpError.TimeoutError => true
    case _ => false
  }

  private def streamText(response: Response[Body]): Eru[HttpError, String] =
    response.body match {
      case Body.Stream(chunks, _, _) =>
        chunks.flatMap(_.toBytes).map(_.asString(Charset.UTF8))
      case Body.Binary(bytes, _) => Eru.succeed(bytes.asString(Charset.UTF8))
      case Body.Text(value, _, _) => Eru.succeed(value)
      case Body.Empty => Eru.succeed("")
    }

  private def callbacks(): AtomicInteger = new AtomicInteger(0)

  private val chunkedHeaders =
    "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\n\r\n"

  test("HttpClient - withStreamingResponse trait default delegates to send and materializes Body.Binary") {
    val uriValue = uri("http://example.invalid/default")
    val stub = new HttpClient {
      def execute[A, B](request: Request[A])(using
        encoder: BodyEncoder[A],
        decoder: BodyDecoder[B]
      ): Eru[HttpError, Response[B]] = Eru.fail(HttpError.ProtocolError("not used", "test"))
      def send[A](request: Request[A])(using encoder: BodyEncoder[A]): Eru[HttpError, Response[Bytes]] =
        Eru.succeed(
          Response(
            status = StatusCode.Ok,
            headers = Headers.empty,
            body = Bytes.fromString("from-send", Charset.UTF8),
            version = HttpVersion.HTTP_1_1
          )
        )
      def queryFormats(uri: Uri): Eru[HttpError, Option[AcceptQuery]] = Eru.succeed(None)
      def shutdown: Eru[Nothing, Unit] = Eru.unit
      def withRequestInterceptor(interceptor: RequestInterceptor): HttpClient = this
      def withResponseInterceptor(interceptor: ResponseInterceptor): HttpClient = this
    }

    val bodyKind = new AtomicReference[String]("")
    val result = stub
      .withStreamingResponse(Request.get(uriValue)) { response =>
        bodyKind.set(response.body.getClass.getSimpleName)
        response.body match {
          case Body.Binary(bytes, _) => Eru.succeed(bytes.asString(Charset.UTF8))
          case other => Eru.fail(HttpError.ProtocolError(s"unexpected body: $other", "test"))
        }
      }
      .assertSuccess

    assertEquals(result, "from-send")
    assertEquals(bodyKind.get(), "Binary")
  }

  test("HttpClient - chunked streaming invokes callback before the server sends the remainder") {
    val releaseServer = new CountDownLatch(1)
    val callbackStarted = new AtomicBoolean(false)
    val serverTimedOut = new AtomicBoolean(false)
    val firstChunkBeforeRelease = new AtomicReference[String]("")
    val capturedStatus = new AtomicReference[StatusCode](StatusCode.Ok)
    val capturedVersion = new AtomicReference[HttpVersion](HttpVersion.HTTP_1_0)
    val capturedBodyKind = new AtomicReference[String]("")
    val capturedContentType = new AtomicReference[Option[String]](None)

    withRawServer { (request, exchange) =>
      if request.path == "/latch" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("first-")
        if !releaseServer.await(2, TimeUnit.SECONDS) then serverTimedOut.set(true)
        exchange.writeChunk("second")
        exchange.finishChunks()
      }
    } { server =>
      val config = HttpClientConfig.default
      val result = runGuarded(config) { client =>
        client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/latch"))) { response =>
          capturedStatus.set(response.status)
          capturedVersion.set(response.version)
          capturedBodyKind.set(response.body.getClass.getSimpleName)
          capturedContentType.set(response.headers.getFirst(HeaderNames.ContentType).map(_.value))
          response.body match {
            case streamBody: Body.Stream =>
              streamBody.chunks.flatMap { stream =>
                stream.pull.flatMap {
                  case Some((chunk, rest)) =>
                    callbackStarted.set(true)
                    firstChunkBeforeRelease.set(chunk.asString(Charset.UTF8))
                    releaseServer.countDown()
                    rest.toBytes.map(bytes => chunk.asString(Charset.UTF8) + bytes.asString(Charset.UTF8))
                  case None =>
                    releaseServer.countDown()
                    Eru.fail(HttpError.ProtocolError("expected a first chunk before release", "test"))
                }
              }
            case other =>
              releaseServer.countDown()
              Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
          }
        }
      }

      assertEquals(awaitSuccess(result), "first-second")
      assert(!serverTimedOut.get(), "server latch expired, so the callback was not invoked headers-first")
      assert(callbackStarted.get(), "callback did not run before the server released the rest of the body")
      assertEquals(firstChunkBeforeRelease.get(), "first-")
      assertEquals(capturedStatus.get(), StatusCode.Ok)
      assertEquals(capturedVersion.get(), HttpVersion.HTTP_1_1)
      assertEquals(capturedBodyKind.get(), "Stream")
      assertEquals(capturedContentType.get(), Some("text/plain"))
    }
  }

  test("HttpClient - chunked multi-chunk incremental consumption reuses the connection on clean completion") {
    val observedPaths = new ConcurrentLinkedQueue[String]()

    withRawServer { (request, exchange) =>
      observedPaths.add(request.path)
      exchange.write(chunkedHeaders)
      exchange.writeChunk("one")
      exchange.writeChunk("two")
      exchange.writeChunk("three")
      exchange.finishChunks()
    } { server =>
      val url = s"http://localhost:${server.port}/chunks"
      val firstChunks = new AtomicReference[List[String]](Nil)
      val result = runGuarded(HttpClientConfig.default) { client =>
        for {
          first <- client.withStreamingResponse(Request.get(uri(url))) { response =>
            response.body match {
              case streamBody: Body.Stream =>
                streamBody.chunks.flatMap { stream =>
                  def loop(
                    current: ChunkStream,
                    acc: List[String]
                  ): Eru[HttpError, String] =
                    current.pull.flatMap {
                      case None =>
                        firstChunks.set(acc.reverse)
                        Eru.succeed(acc.reverse.mkString)
                      case Some((chunk, rest)) =>
                        loop(rest, chunk.asString(Charset.UTF8) :: acc)
                    }
                  loop(stream, Nil)
                }
              case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
            }
          }
          second <- client.withStreamingResponse(Request.get(uri(url))) { response =>
            streamText(response)
          }
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assertEquals(firstChunks.get(), List("one", "two", "three"))
      assertEquals(first, "onetwothree")
      assertEquals(second, "onetwothree")
      assertEquals(observedPaths.toArray.toList, List("/chunks", "/chunks"))
      assertEquals(server.connections, 1, "clean chunked consumption should release the connection for reuse")
      assertEquals(server.requests, 2)
    }
  }

  test("HttpClient - fixed Content-Length streams Body.Stream and bodyless responses arrive as Body.Empty") {
    withRawServer { (request, exchange) =>
      request.path match {
        case "/fixed" =>
          exchange.write(
            "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 5\r\n\r\nhello"
          )
        case "/head" =>
          exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 99\r\n\r\n")
        case "/no-content" =>
          exchange.write("HTTP/1.1 204 No Content\r\n\r\n")
        case "/not-modified" =>
          exchange.write("HTTP/1.1 304 Not Modified\r\n\r\n")
        case _ =>
          exchange.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")
      }
    } { server =>
      val url = s"http://localhost:${server.port}"
      val observed = new AtomicReference[List[(String, String)]](Nil)
      val result = runGuarded(HttpClientConfig.default) { client =>
        def call(path: String, method: Method = Method.GET): Eru[HttpError, Unit] =
          client.withStreamingResponse(Request[Body](method, uri(url + path), Headers.empty, Body.Empty)) { response =>
            for {
              text <- response.body match {
                case Body.Binary(bytes, _) => Eru.succeed(s"Binary:${bytes.asString(Charset.UTF8)}")
                case Body.Empty => Eru.succeed("Empty")
                case Body.Stream(chunks, contentLength, _) =>
                  chunks
                    .flatMap(_.toBytes)
                    .map(bytes => s"Stream(${contentLength.getOrElse("none")}):${bytes.asString(Charset.UTF8)}")
                case other => Eru.succeed(other.toString)
              }
              _ <- Eru.effect {
                observed.set(observed.get() :+ (path -> text))
              }.mapError(e => HttpError.NetworkError(e.getMessage, Some(e)))
            } yield ()
          }

        for {
          _ <- call("/fixed")
          _ <- call("/head", Method.HEAD)
          _ <- call("/no-content")
          _ <- call("/not-modified")
          sent <- client.send(Request.get(uri(url + "/fixed")))
        } yield sent.body.asString(Charset.UTF8)
      }

      assertEquals(awaitSuccess(result), "hello")
      assertEquals(
        observed.get(),
        List(
          "/fixed" -> "Stream(5):hello",
          "/head" -> "Empty",
          "/no-content" -> "Empty",
          "/not-modified" -> "Empty"
        )
      )
      assertEquals(server.connections, 1)
    }
  }

  test("HttpClient - fixed Content-Length streaming invokes callback before the server sends the remainder") {
    val releaseServer = new CountDownLatch(1)
    val callbackStarted = new AtomicBoolean(false)
    val serverTimedOut = new AtomicBoolean(false)
    val firstChunkBeforeRelease = new AtomicReference[String]("")
    val capturedStatus = new AtomicReference[StatusCode](StatusCode.Ok)
    val capturedVersion = new AtomicReference[HttpVersion](HttpVersion.HTTP_1_0)
    val capturedBodyKind = new AtomicReference[String]("")
    val capturedContentLength = new AtomicReference[Option[Long]](None)
    val capturedContentType = new AtomicReference[Option[String]](None)

    withRawServer { (request, exchange) =>
      if request.path == "/fixed-latch" then {
        exchange.write(
          "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nContent-Length: 12\r\n\r\nfirst-"
        )
        if !releaseServer.await(2, TimeUnit.SECONDS) then serverTimedOut.set(true)
        exchange.write("second")
      }
    } { server =>
      val result = runGuarded(HttpClientConfig.default) { client =>
        client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/fixed-latch"))) { response =>
          capturedStatus.set(response.status)
          capturedVersion.set(response.version)
          capturedBodyKind.set(response.body.getClass.getSimpleName)
          capturedContentType.set(response.headers.getFirst(HeaderNames.ContentType).map(_.value))
          response.body match {
            case streamBody: Body.Stream =>
              capturedContentLength.set(streamBody.contentLength)
              streamBody.chunks.flatMap { stream =>
                stream.pull.flatMap {
                  case Some((chunk, rest)) =>
                    callbackStarted.set(true)
                    firstChunkBeforeRelease.set(chunk.asString(Charset.UTF8))
                    releaseServer.countDown()
                    rest.toBytes.map(bytes => chunk.asString(Charset.UTF8) + bytes.asString(Charset.UTF8))
                  case None =>
                    releaseServer.countDown()
                    Eru.fail(HttpError.ProtocolError("expected a first chunk before release", "test"))
                }
              }
            case other =>
              releaseServer.countDown()
              Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
          }
        }
      }

      assertEquals(awaitSuccess(result), "first-second")
      assert(!serverTimedOut.get(), "server latch expired, so the callback was not invoked headers-first")
      assert(callbackStarted.get(), "callback did not run before the server released the rest of the body")
      assertEquals(firstChunkBeforeRelease.get(), "first-")
      assertEquals(capturedStatus.get(), StatusCode.Ok)
      assertEquals(capturedVersion.get(), HttpVersion.HTTP_1_1)
      assertEquals(capturedBodyKind.get(), "Stream")
      assertEquals(capturedContentLength.get(), Some(12L))
      assertEquals(capturedContentType.get(), Some("text/plain"))
    }
  }

  test("HttpClient - fixed streaming clean consumption reuses the connection and restores the reader timeout") {
    withRawServer { (request, exchange) =>
      request.path match {
        case "/fixed" =>
          exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 5\r\n\r\nhello")
        case "/slow" =>
          exchange.write(chunkedHeaders)
          exchange.writeChunk("a")
          Thread.sleep(500)
          exchange.writeChunk("b")
          exchange.finishChunks()
      }
    } { server =>
      val config = HttpClientConfig.default.copy(requestTimeout = 300.millis).withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          first <- client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/fixed"))) {
            streamText
          }
          second <- client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/fixed"))) {
            streamText
          }
          third <- client.send(Request.get(uri(s"http://localhost:${server.port}/slow")))
        } yield (first, second, third.body.asString(Charset.UTF8))
      }

      assertEquals(awaitSuccess(result), ("hello", "hello", "ab"))
      assertEquals(server.connections, 1, "clean fixed streaming consumption must release the connection for reuse")
      assertEquals(server.requests, 3)
    }
  }

  test("HttpClient - redirect with a fixed intermediate body delivers a fixed streaming final response and cookies") {
    val callbackCount = callbacks()
    val observedCookie = new AtomicReference[Option[String]](None)

    withRawServer { (request, exchange) =>
      request.path match {
        case "/start" =>
          exchange.write(
            "HTTP/1.1 302 Found\r\nLocation: /final\r\nSet-Cookie: route=final; Path=/\r\n" +
              "Content-Length: 4\r\n\r\nskip"
          )
        case "/final" =>
          observedCookie.set(request.header("cookie"))
          exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 7\r\n\r\nfinal!!")
        case _ =>
          exchange.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")
      }
    } { server =>
      val jar = CookieJar.inMemory.assertSuccess
      val config = HttpClientConfig.default
        .copy(cookieJar = Some(jar))
        .withMaxConnections(1)
      val result = runGuarded(config) { client =>
        client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/start"))) { response =>
          callbackCount.incrementAndGet()
          response.body match {
            case streamBody: Body.Stream =>
              streamBody.chunks
                .flatMap(_.toBytes)
                .map(bytes => (response.status, streamBody.contentLength, bytes.asString(Charset.UTF8)))
            case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
          }
        }
      }

      assertEquals(awaitSuccess(result), (StatusCode.Ok, Some(7L), "final!!"))
      assertEquals(callbackCount.get(), 1)
      assertEquals(server.requests, 2)
      assertEquals(server.connections, 2, "the intermediate fixed redirect connection must be removed, not reused")
      assertEquals(observedCookie.get(), Some("route=final"))
    }
  }

  test(
    "HttpClient - response interceptor sees fixed responses as Body.Stream and reuse follows underlying consumption"
  ) {
    val seenKinds = new AtomicReference[List[String]](Nil)
    val seenLengths = new AtomicReference[List[Option[Long]]](Nil)

    withRawServer { (request, exchange) =>
      if request.path == "/unconsumed" || request.path == "/consumed" then {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\nunderlying")
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      def record(response: Response[Body]): Unit = {
        seenKinds.set(seenKinds.get() :+ response.body.getClass.getSimpleName)
        response.body match {
          case streamBody: Body.Stream =>
            seenLengths.set(seenLengths.get() :+ streamBody.contentLength)
          case _ => seenLengths.set(seenLengths.get() :+ None)
        }
      }
      val unconsumedInterceptor: ResponseInterceptor = response => {
        record(response)
        Eru.succeed(response.copy(body = Body.Text("replaced-unconsumed")))
      }
      val consumedInterceptor: ResponseInterceptor = response => {
        record(response)
        response.body match {
          case streamBody: Body.Stream =>
            streamBody.chunks
              .flatMap(_.toBytes)
              .map(_ => response.copy(body = Body.Text("replaced-consumed")))
          case _ => Eru.succeed(response.copy(body = Body.Text("replaced-consumed")))
        }
      }

      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          unconsumed <- client
            .withResponseInterceptor(unconsumedInterceptor)
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/unconsumed"))) {
              streamText
            }
            .attempt
          consumed <- client
            .withResponseInterceptor(consumedInterceptor)
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/consumed"))) {
              streamText
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (unconsumed, consumed, next)
      }

      val (unconsumed, consumed, next) = awaitSuccess(result)
      assertEquals(expectSuccess(unconsumed), "replaced-unconsumed")
      assertEquals(expectSuccess(consumed), "replaced-consumed")
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(seenKinds.get(), List("Stream", "Stream"))
      assertEquals(seenLengths.get(), List(Some(10L), Some(10L)))
      assertEquals(
        server.connections,
        2,
        "unconsumed fixed interceptor body removes its connection; consumed body and next send reuse the second"
      )
    }
  }

  test("HttpClient - follows a 302 to a chunked final response, invokes use once, and does not leak redirect permits") {
    val callbackCount = callbacks()

    withRawServer { (request, exchange) =>
      request.path match {
        case "/start" =>
          exchange.write("HTTP/1.1 302 Found\r\nLocation: /final\r\nContent-Length: 0\r\n\r\n")
        case "/final" =>
          exchange.write(chunkedHeaders)
          exchange.writeChunk("final-payload")
          exchange.finishChunks()
        case _ =>
          exchange.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/start"))) { response =>
          callbackCount.incrementAndGet()
          for {
            text <- streamText(response)
          } yield (response.status, text)
        }
      }

      val (status, body) = awaitSuccess(result)
      assertEquals(status, StatusCode.Ok)
      assertEquals(body, "final-payload")
      assertEquals(callbackCount.get(), 1)
      assertEquals(server.requests, 2)
      assertEquals(server.connections, 2, "the intermediate redirect connection must be removed, not reused")
    }
  }

  test("HttpClient - follows a 303 POST as a bodyless GET with content headers removed") {
    val callbackCount = callbacks()
    val observed = new AtomicReference[String]("")

    val handler: RequestHandler = req =>
      req.uri.path match {
        case "/start" =>
          Response[Body](StatusCode.SeeOther, Headers.empty, Body.Empty)
            .withLocation(uri("/final"))
            .mapError(e => HttpError.InvalidResponse(InvalidResponse(s"Invalid Location: $e", "RFC 9110")))
        case "/final" =>
          val summary =
            s"method=${req.method.value};bodyEmpty=${req.body.isEmpty};" +
              s"contentType=${req.headers.contains(HeaderNames.ContentType)};" +
              s"contentLength=${req.headers.contains(HeaderNames.ContentLength)};" +
              s"xCustom=${req.headers.getFirst("X-Custom").map(_.value).getOrElse("absent")}"
          observed.set(summary)
          val stream = ChunkStream.fromString(summary)
          Eru.succeed(
            Response(StatusCode.Ok, Headers.empty, Body.Stream(Eru.succeed(stream), None))
          )
        case _ =>
          Eru.succeed(Response(StatusCode.NotFound, Headers.empty, Body.text("Not Found")))
      }

    val result = HttpServer
      .scoped(HttpServerConfig.localhost.withPort(0))(handler) { server =>
        for {
          address <- server.start
          targetUri <- parseUri(s"http://localhost:${address.port}/start")
          request <- Request
            .post(targetUri, Body.text("post-payload", MediaType.textPlain))
            .addHeader("X-Custom", "kept")
            .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid header: $e", "RFC 9110")))
          response <- HttpClient.scoped(HttpClientConfig.default) { client =>
            client.withStreamingResponse(request) { finalResponse =>
              callbackCount.incrementAndGet()
              streamText(finalResponse).map(body => (finalResponse.status, body))
            }
          }
        } yield response
      }
      .assertSuccess

    val (status, body) = result
    assertEquals(status, StatusCode.Ok)
    assertEquals(body, observed.get())
    assertEquals(callbackCount.get(), 1)
    assert(body.startsWith("method=GET;bodyEmpty=true;"), s"expected bodyless GET, got: $body")
    assert(body.contains("contentType=false"), s"Content-Type leaked after 303: $body")
    assert(body.contains("contentLength=false"), s"Content-Length leaked after 303: $body")
    assert(body.contains("xCustom=kept"), s"custom header lost after 303: $body")
  }

  test("HttpClient - followRedirects=false passes the redirect response to use with a live stream") {
    val callbackCount = callbacks()
    val observedPaths = new ConcurrentLinkedQueue[String]()

    withRawServer { (request, exchange) =>
      observedPaths.add(request.path)
      exchange.write(
        "HTTP/1.1 302 Found\r\nLocation: /never\r\nTransfer-Encoding: chunked\r\n\r\n"
      )
      exchange.writeChunk("redirect-body")
      exchange.finishChunks()
    } { server =>
      val config = HttpClientConfig.default.copy(followRedirects = false)
      val result = runGuarded(config) { client =>
        client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/start"))) { response =>
          callbackCount.incrementAndGet()
          for {
            bodyKind = response.body.getClass.getSimpleName
            text <- streamText(response)
          } yield (response.status, bodyKind, text)
        }
      }

      val (status, bodyKind, body) = awaitSuccess(result)
      assertEquals(status, StatusCode.Found)
      assertEquals(bodyKind, "Stream")
      assertEquals(body, "redirect-body")
      assertEquals(callbackCount.get(), 1)
      assertEquals(observedPaths.toArray.toList, List("/start"))
      assertEquals(server.requests, 1)
    }
  }

  test("HttpClient - stops following redirects at maxRedirects and returns the last redirect to use") {
    val callbackCount = callbacks()

    withRawServer { (request, exchange) =>
      exchange.write(
        "HTTP/1.1 302 Found\r\nLocation: /loop\r\nTransfer-Encoding: chunked\r\n\r\n"
      )
      exchange.writeChunk(s"hop-${request.path}")
      exchange.finishChunks()
    } { server =>
      val config = HttpClientConfig.default.copy(maxRedirects = 2).withMaxConnections(1)
      val result = runGuarded(config) { client =>
        client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/loop"))) { response =>
          callbackCount.incrementAndGet()
          streamText(response).map(body => (response.status, body))
        }
      }

      val (status, body) = awaitSuccess(result)
      assertEquals(status, StatusCode.Found)
      assertEquals(body, "hop-/loop")
      assertEquals(callbackCount.get(), 1)
      assertEquals(server.requests, 3, "original request plus maxRedirects hops")
      assertEquals(server.connections, 3)
    }
  }

  test("HttpClient - redirect errors fail before use and remove the hop connection") {
    val callbackCount = callbacks()

    withRawServer { (request, exchange) =>
      request.path match {
        case "/missing" =>
          exchange.write("HTTP/1.1 302 Found\r\nContent-Length: 0\r\n\r\n")
        case "/bad-scheme" =>
          exchange.write("HTTP/1.1 302 Found\r\nLocation: ftp://example.invalid/x\r\nContent-Length: 0\r\n\r\n")
        case "/ok" =>
          exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
        case _ =>
          exchange.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\n\r\n")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          missing <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/missing"))) { response =>
              callbackCount.incrementAndGet()
              streamText(response).map(_ => response.status)
            }
            .attempt
          badScheme <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/bad-scheme"))) { response =>
              callbackCount.incrementAndGet()
              streamText(response).map(_ => response.status)
            }
            .attempt
          ok <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (missing, badScheme, ok)
      }

      val (missing, badScheme, ok) = awaitSuccess(result)
      assert(isProtocolError(expectFailure(missing)))
      assert(isProtocolError(expectFailure(badScheme)))
      assertEquals(callbackCount.get(), 0)
      assertEquals(expectSuccess(ok).status, StatusCode.Ok)
      assertEquals(server.connections, 3, "each failed redirect hop must free its connection permit")
    }
  }

  test("HttpClient - request validation and encoding failures occur before any connection or callback") {
    val callbackCount = callbacks()

    withRawServer { (_, exchange) =>
      exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
    } { server =>
      val url = s"http://localhost:${server.port}/"
      val failingEncoder = new BodyEncoder[String] {
        def encode(value: String, mediaType: Option[MediaType]): Eru[EncodeError, Body] =
          Eru.fail(EncodeError("encoder failed"))
        def defaultMediaType: MediaType = MediaType.textPlain
      }

      val result = runGuarded(HttpClientConfig.default) { client =>
        for {
          getWithBody <- client
            .withStreamingResponse(Request[Body](Method.GET, uri(url), Headers.empty, Body.Text("x"))) { response =>
              callbackCount.incrementAndGet()
              streamText(response).map(_ => ())
            }
            .attempt
          queryWithoutContentType <- client
            .withStreamingResponse(Request.query(uri(url), Body.Text("q", None, Charset.UTF8))) { response =>
              callbackCount.incrementAndGet()
              streamText(response).map(_ => ())
            }
            .attempt
          missingHost <- client
            .withStreamingResponse(Request.get(uri("/relative-only"))) { response =>
              callbackCount.incrementAndGet()
              streamText(response).map(_ => ())
            }
            .attempt
          encodeFailure <- client
            .withStreamingResponse(Request(Method.POST, uri(url), Headers.empty, "value")) { response =>
              callbackCount.incrementAndGet()
              streamText(response).map(_ => ())
            }(using failingEncoder)
            .attempt
        } yield (getWithBody, queryWithoutContentType, missingHost, encodeFailure)
      }

      val (getWithBody, queryWithoutContentType, missingHost, encodeFailure) = awaitSuccess(result)
      assert(isInvalidRequest(expectFailure(getWithBody)))
      assert(isInvalidRequest(expectFailure(queryWithoutContentType)))
      assert(isInvalidRequest(expectFailure(missingHost)))
      assert(isBodyEncodeError(expectFailure(encodeFailure)))
      assertEquals(callbackCount.get(), 0)
      assertEquals(server.connections, 0)
    }
  }

  test("HttpClient - POST with an in-memory body reaches the server and streams the response") {
    val observedMethod = new AtomicReference[String]("")
    val observedBody = new AtomicReference[String]("")
    val observedContentType = new AtomicReference[Option[String]](None)
    val observedContentLength = new AtomicReference[Option[String]](None)

    withRawServer { (request, exchange) =>
      observedMethod.set(request.method)
      observedBody.set(request.bodyText)
      observedContentType.set(request.header("content-type"))
      observedContentLength.set(request.header("content-length"))
      exchange.write(chunkedHeaders)
      exchange.writeChunk("echo:")
      exchange.writeChunk(request.bodyText)
      exchange.finishChunks()
    } { server =>
      val result = runGuarded(HttpClientConfig.default) { client =>
        client.withStreamingResponse(
          Request.post(uri(s"http://localhost:${server.port}/echo"), Body.text("payload", MediaType.textPlain))
        ) { response =>
          streamText(response).map(body => (response.status, body))
        }
      }

      val (status, body) = awaitSuccess(result)
      assertEquals(status, StatusCode.Ok)
      assertEquals(body, "echo:payload")
      assertEquals(observedMethod.get(), "POST")
      assertEquals(observedBody.get(), "payload")
      assertEquals(observedContentType.get(), Some("text/plain"))
      assertEquals(observedContentLength.get(), Some("7"))
    }
  }

  test("HttpClient - request and response interceptors run inside the scope in FIFO order") {
    val requestHeader = new AtomicReference[Option[String]](None)
    val order = new AtomicReference[List[String]](Nil)
    val responseHeader = new AtomicReference[Option[String]](None)

    withRawServer { (request, exchange) =>
      requestHeader.set(request.header("x-request-intercepted"))
      exchange.write(
        "HTTP/1.1 200 OK\r\nContent-Type: text/plain\r\nTransfer-Encoding: chunked\r\nX-Origin: wire\r\n\r\n"
      )
      exchange.writeChunk("intercepted-body")
      exchange.finishChunks()
    } { server =>
      val firstInterceptor: ResponseInterceptor = response =>
        Eru.effect {
          order.set(order.get() :+ "first")
        }
          .mapError(e => HttpError.NetworkError(e.getMessage, Some(e)))
          .flatMap(_ =>
            response
              .addHeader("X-First", "1")
              .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid header: $e", "RFC 9110")))
          )
      val secondInterceptor: ResponseInterceptor = response =>
        Eru.effect {
          order.set(order.get() :+ "second")
          responseHeader.set(response.headers.getFirst("X-First").map(_.value))
        }
          .mapError(e => HttpError.NetworkError(e.getMessage, Some(e)))
          .flatMap(_ =>
            response
              .addHeader("X-Second", "2")
              .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid header: $e", "RFC 9110")))
          )

      val result = runGuarded(HttpClientConfig.default) { client =>
        val configured = client
          .withRequestInterceptor(Interceptor.addHeader("X-Request-Intercepted", "yes"))
          .withResponseInterceptor(firstInterceptor)
          .withResponseInterceptor(secondInterceptor)
        configured.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/"))) { response =>
          for {
            text <- streamText(response)
            headers = (
              response.headers.getFirst("X-Origin").map(_.value),
              response.headers.getFirst("X-First").map(_.value),
              response.headers.getFirst("X-Second").map(_.value)
            )
          } yield (text, s"${headers._1}|${headers._2}|${headers._3}")
        }
      }

      val (body, addedHeaders) = awaitSuccess(result)
      assertEquals(body, "intercepted-body")
      assertEquals(requestHeader.get(), Some("yes"))
      assertEquals(order.get(), List("first", "second"))
      assertEquals(responseHeader.get(), Some("1"))
      assertEquals(addedHeaders, "Some(wire)|Some(1)|Some(2)")
    }
  }

  test("HttpClient - a failing response interceptor prevents use and removes the connection") {
    val callbackCount = callbacks()
    val failOnce = new AtomicBoolean(true)

    withRawServer { (request, exchange) =>
      if request.path == "/fail" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("never-delivered")
        exchange.finishChunks()
      } else {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("second-ok")
        exchange.finishChunks()
      }
    } { server =>
      val interceptor: ResponseInterceptor = response =>
        if failOnce.compareAndSet(true, false) then Eru.fail(HttpError.ProtocolError("interceptor failed", "test"))
        else Eru.succeed(response)

      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        val configured = client.withResponseInterceptor(interceptor)
        for {
          first <- configured
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/fail"))) { response =>
              callbackCount.incrementAndGet()
              streamText(response)
            }
            .attempt
          second <- configured
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/ok"))) { response =>
              callbackCount.incrementAndGet()
              streamText(response)
            }
            .attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      val firstError = expectFailure(first)
      assert(isProtocolError(firstError))
      assertEquals(firstError.message, "interceptor failed (test)")
      assertEquals(callbackCount.get(), 1, "the failed request must not invoke use")
      assertEquals(expectSuccess(second), "second-ok")
      assertEquals(server.connections, 2, "the failed interceptor hop must remove its connection")
    }
  }

  test("HttpClient - callback failure removes the connection and releases the permit") {
    val callbackCount = callbacks()
    val serverObservedClose = new AtomicBoolean(false)

    withRawServer { (request, exchange) =>
      if request.path == "/held" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("first")
        serverObservedClose.set(exchange.awaitClientClose(2000))
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          first <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/held"))) { response =>
              callbackCount.incrementAndGet()
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.flatMap {
                      case Some((chunk, _)) =>
                        Eru.effect { chunk.size }
                          .mapError(e => HttpError.NetworkError(e.getMessage, Some(e)))
                          .flatMap(_ => Eru.fail(HttpError.ProtocolError("callback failed", "test")))
                      case None =>
                        Eru.fail(HttpError.ProtocolError("expected a chunk", "test"))
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            .attempt
          second <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assertEquals(callbackCount.get(), 1)
      assertEquals(expectFailure(first).message, "callback failed (test)")
      assertEquals(expectSuccess(second).status, StatusCode.Ok)
      assert(serverObservedClose.get(), "server should observe the connection close after callback failure")
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - early return without consuming the body closes the connection without draining") {
    val callbackCount = callbacks()
    val serverObservedClose = new AtomicBoolean(false)

    withRawServer { (request, exchange) =>
      if request.path == "/held" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("first")
        serverObservedClose.set(exchange.awaitClientClose(2000))
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          first <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/held"))) { _ =>
              callbackCount.incrementAndGet()
              Eru.succeed("returned-early")
            }
            .attempt
          second <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assertEquals(callbackCount.get(), 1)
      assertEquals(expectSuccess(first), "returned-early")
      assertEquals(expectSuccess(second).status, StatusCode.Ok)
      assert(serverObservedClose.get(), "server should observe the connection close on early return")
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - early return after one chunk closes the connection and releases the permit") {
    val callbackCount = callbacks()
    val serverObservedClose = new AtomicBoolean(false)

    withRawServer { (request, exchange) =>
      if request.path == "/held" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("partial")
        serverObservedClose.set(exchange.awaitClientClose(2000))
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          first <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/held"))) { response =>
              callbackCount.incrementAndGet()
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.map {
                      case Some((chunk, _)) => chunk.asString(Charset.UTF8)
                      case None => ""
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            .attempt
          second <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assertEquals(callbackCount.get(), 1)
      assertEquals(expectSuccess(first), "partial")
      assertEquals(expectSuccess(second).status, StatusCode.Ok)
      assert(serverObservedClose.get(), "server should observe the connection close after early chunk return")
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - Connection: close removes the connection even after clean chunked consumption") {
    withRawServer { (request, exchange) =>
      if request.path == "/close" then {
        exchange.write(
          "HTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\nConnection: close\r\n\r\n"
        )
        exchange.writeChunk("closing")
        exchange.finishChunks()
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          first <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/close"))) { response =>
              streamText(response)
            }
            .attempt
          second <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assertEquals(expectSuccess(first), "closing")
      assertEquals(expectSuccess(second).status, StatusCode.Ok)
      assertEquals(server.connections, 2, "Connection: close must not return the connection to the pool")
    }
  }

  test("HttpClient - extra bytes after a clean chunked body remove the connection and fail with ProtocolError") {
    withRawServer { (request, exchange) =>
      if request.path == "/extra" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("body")
        exchange.write("0\r\n\r\nJUNK")
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          extra <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/extra"))) { response =>
              streamText(response)
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (extra, next)
      }

      val (extra, next) = awaitSuccess(result)
      val error = expectFailure(extra)
      assert(isProtocolError(error))
      assert(error.message.contains("Unexpected bytes after the response body"), error.message)
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - timeout during a live stream pull propagates TimeoutError and releases the permit") {
    val firstChunk = new AtomicReference[String]("")
    val serverObservedClose = new AtomicBoolean(false)

    withRawServer { (request, exchange) =>
      if request.path == "/stall" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("first")
        serverObservedClose.set(exchange.awaitClientClose(2000))
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.copy(requestTimeout = 200.millis).withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          streamOutcome <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/stall"))) { response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.flatMap {
                      case Some((chunk, rest)) =>
                        firstChunk.set(chunk.asString(Charset.UTF8))
                        rest.pull.flatMap {
                          case None => Eru.succeed("unexpected-completion")
                          case Some(_) => Eru.fail(HttpError.ProtocolError("unexpected chunk after stall", "test"))
                        }
                      case None => Eru.fail(HttpError.ProtocolError("expected first chunk", "test"))
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (streamOutcome, next)
      }

      val (streamOutcome, next) = awaitSuccess(result)
      val timeoutError = expectFailure(streamOutcome)
      assert(isTimeoutError(timeoutError), s"expected TimeoutError, got $timeoutError")
      assertEquals(firstChunk.get(), "first")
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assert(serverObservedClose.get(), "stream timeout should remove and close the connection")
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - reader timeout is restored so a reused connection serves a slower normal chunked send") {
    withRawServer { (request, exchange) =>
      if request.path == "/fast" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("fast")
        exchange.finishChunks()
      } else if request.path == "/slow" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("a")
        Thread.sleep(500)
        exchange.writeChunk("b")
        exchange.finishChunks()
      }
    } { server =>
      val config = HttpClientConfig.default.copy(requestTimeout = 300.millis)
      val result = runGuarded(config) { client =>
        for {
          first <- client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/fast"))) { response =>
            streamText(response)
          }
          second <- client.send(Request.get(uri(s"http://localhost:${server.port}/slow"))).attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assertEquals(first, "fast")
      assertEquals(expectSuccess(second).body.asString(Charset.UTF8), "ab")
      assertEquals(server.connections, 1, "normal send should reuse the pooled connection")
    }
  }

  test("HttpClient - raw chunked body over maxResponseBytes fails with the maxResponseBytes shape") {
    val delivered = new AtomicInteger(0)
    val serverObservedClose = new AtomicBoolean(false)

    withRawServer { (request, exchange) =>
      if request.path == "/over" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("12345")
        exchange.writeChunk("678901")
        exchange.finishChunks()
        serverObservedClose.set(exchange.awaitClientClose(2000))
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default
        .withAutomaticDecompression(false)
        .withMaxResponseBytes(10)
        .withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          streamOutcome <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/over"))) { response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    def loop(current: ChunkStream): Eru[HttpError, Unit] =
                      current.pull.flatMap {
                        case None => Eru.succeed(())
                        case Some((chunk, rest)) =>
                          Eru.effect { delivered.addAndGet(chunk.bytes.length); () }
                            .mapError(e => HttpError.NetworkError(e.getMessage, Some(e)))
                            .flatMap(_ => loop(rest))
                      }
                    loop(stream)
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (streamOutcome, next)
      }

      val (streamOutcome, next) = awaitSuccess(result)
      val error = expectFailure(streamOutcome)
      error match {
        case HttpError.NetworkError(message, _) =>
          assert(message.contains("maxResponseBytes=10"), message)
        case other => fail(s"expected NetworkError with maxResponseBytes, got $other")
      }
      assert(delivered.get() <= 10, s"delivered ${delivered.get()} bytes past cap")
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assert(serverObservedClose.get(), "raw cap failure should remove the connection")
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - compressed chunked compound bomb fails with maxDecompressedBytes shape") {
    val plain = Bytes.fromArray(Array.fill[Byte](128 * 1024)('x'.toByte))
    val compressed = Compression.compress(plain, ContentEncoding.Gzip).assertSuccess
    val delivered = new AtomicInteger(0)

    withRawServer { (request, exchange) =>
      if request.path == "/bomb" then {
        exchange.write(
          "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n"
        )
        val half = compressed.length / 2
        exchange.writeChunkBytes(java.util.Arrays.copyOfRange(compressed.unsafeArray, 0, half))
        exchange.writeChunkBytes(java.util.Arrays.copyOfRange(compressed.unsafeArray, half, compressed.length))
        exchange.finishChunks()
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default
        .withMaxDecompressedBytes(64L * 1024)
        .withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          streamOutcome <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/bomb"))) { response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    def loop(current: ChunkStream): Eru[HttpError, Unit] =
                      current.pull.flatMap {
                        case None => Eru.succeed(())
                        case Some((chunk, rest)) =>
                          Eru.effect { delivered.addAndGet(chunk.bytes.length); () }
                            .mapError(e => HttpError.NetworkError(e.getMessage, Some(e)))
                            .flatMap(_ => loop(rest))
                      }
                    loop(stream)
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (streamOutcome, next)
      }

      val (streamOutcome, next) = awaitSuccess(result)
      val error = expectFailure(streamOutcome)
      error match {
        case HttpError.NetworkError(message, _) =>
          assert(message.contains("maxDecompressedBytes=65536"), message)
          assert(message.contains("Decompression failed"), message)
        case other => fail(s"expected decompression NetworkError, got $other")
      }
      assert(delivered.get() <= 64 * 1024, s"delivered ${delivered.get()} decompressed bytes past cap")
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - compressed chunked stream under cap streams incrementally and strips encoding headers") {
    val plaintext = "hello compressed streaming payload"
    val compressed = Compression
      .compress(Bytes.fromString(plaintext, Charset.UTF8), ContentEncoding.Gzip)
      .assertSuccess
    val headerEncoding = new AtomicReference[Option[String]](None)
    val headerLength = new AtomicReference[Option[String]](None)

    withRawServer { (_, exchange) =>
      exchange.write(
        "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n"
      )
      val half = compressed.length / 2
      exchange.writeChunkBytes(java.util.Arrays.copyOfRange(compressed.unsafeArray, 0, half))
      exchange.writeChunkBytes(java.util.Arrays.copyOfRange(compressed.unsafeArray, half, compressed.length))
      exchange.finishChunks()
    } { server =>
      val result = runGuarded(HttpClientConfig.default) { client =>
        client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/gz"))) { response =>
          headerEncoding.set(response.headers.getFirst(HeaderNames.ContentEncoding).map(_.value))
          headerLength.set(response.headers.getFirst(HeaderNames.ContentLength).map(_.value))
          streamText(response)
        }
      }

      assertEquals(awaitSuccess(result), plaintext)
      assertEquals(headerEncoding.get(), None)
      assertEquals(headerLength.get(), None)
    }
  }

  test("HttpClient - raw cap on a compressed chunked stream surfaces the maxResponseBytes shape") {
    val compressed = Compression
      .compress(Bytes.fromString("raw-cap-payload", Charset.UTF8), ContentEncoding.Gzip)
      .assertSuccess

    withRawServer { (_, exchange) =>
      exchange.write(
        "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n"
      )
      exchange.writeChunkBytes(compressed.unsafeArray)
      exchange.finishChunks()
    } { server =>
      val config = HttpClientConfig.default
        .withMaxResponseBytes(10)
        .withMaxDecompressedBytes(64L * 1024)
      val result = runGuarded(config) { client =>
        client
          .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/raw-cap"))) { response =>
            streamText(response)
          }
          .attempt
      }

      val error = expectFailure(awaitSuccess(result))
      error match {
        case HttpError.NetworkError(message, _) =>
          assert(message.contains("maxResponseBytes=10"), message)
          assert(!message.contains("maxDecompressedBytes"), message)
        case other => fail(s"expected maxResponseBytes NetworkError, got $other")
      }
      assertEquals(server.requests, 1)
    }
  }

  test("HttpClient - fixed Content-Length over maxResponseBytes fails before use") {
    val callbackCount = callbacks()

    withRawServer { (_, exchange) =>
      exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\n01234567890123456789")
    } { server =>
      val config = HttpClientConfig.default.withMaxResponseBytes(10)
      val result = runGuarded(config) { client =>
        client
          .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/fixed"))) { response =>
            callbackCount.incrementAndGet()
            streamText(response)
          }
          .attempt
      }

      val error = expectFailure(awaitSuccess(result))
      error match {
        case HttpError.NetworkError(message, _) =>
          assert(message.contains("maxResponseBytes=10"), message)
        case other => fail(s"expected maxResponseBytes NetworkError, got $other")
      }
      assertEquals(callbackCount.get(), 0)
    }
  }

  test("HttpClient - compressed early exit closes the decompressor and releases the permit") {
    val plain = Bytes.fromArray(Array.fill[Byte](64 * 1024)('z'.toByte))
    val compressed = Compression.compress(plain, ContentEncoding.Gzip).assertSuccess
    val serverObservedClose = new AtomicBoolean(false)

    withRawServer { (request, exchange) =>
      if request.path == "/gz-held" then {
        exchange.write(
          "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n"
        )
        exchange.writeChunkBytes(compressed.unsafeArray)
        serverObservedClose.set(exchange.awaitClientClose(2000))
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          first <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/gz-held"))) { response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.map {
                      case Some((chunk, _)) => chunk.asString(Charset.UTF8)
                      case None => ""
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            .attempt
          second <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assert(first.isSuccess, s"expected first chunk, got $first")
      assertEquals(expectSuccess(second).status, StatusCode.Ok)
      assert(serverObservedClose.get(), "compressed early exit should close the decompressor and connection")
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - response interceptor body replacement keeps reuse tied to the underlying parser stream") {
    withRawServer { (request, exchange) =>
      if request.path == "/unconsumed" || request.path == "/consumed" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("underlying")
        exchange.finishChunks()
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val unconsumedInterceptor: ResponseInterceptor =
        response => Eru.succeed(response.copy(body = Body.Text("replaced-unconsumed")))
      val consumedInterceptor: ResponseInterceptor = response =>
        response.body match {
          case streamBody: Body.Stream =>
            streamBody.chunks
              .flatMap(_.toBytes)
              .map(_ => response.copy(body = Body.Text("replaced-consumed")))
          case _ => Eru.succeed(response.copy(body = Body.Text("replaced-consumed")))
        }

      val result = runGuarded(config) { client =>
        for {
          unconsumed <- client
            .withResponseInterceptor(unconsumedInterceptor)
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/unconsumed"))) { response =>
              streamText(response)
            }
            .attempt
          consumed <- client
            .withResponseInterceptor(consumedInterceptor)
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/consumed"))) { response =>
              streamText(response)
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (unconsumed, consumed, next)
      }

      val (unconsumed, consumed, next) = awaitSuccess(result)
      assertEquals(expectSuccess(unconsumed), "replaced-unconsumed")
      assertEquals(expectSuccess(consumed), "replaced-consumed")
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(
        server.connections,
        2,
        "unconsumed interceptor body removes its connection; consumed body and next send reuse the second"
      )
    }
  }

  test("HttpClient - chunk framing failure propagates through a live stream pull and removes the connection") {
    withRawServer { (request, exchange) =>
      if request.path == "/bad-chunk" then {
        exchange.write(chunkedHeaders)
        exchange.write("ZZZ\r\n")
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          bad <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/bad-chunk"))) { response =>
              streamText(response)
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (bad, next)
      }

      val (bad, next) = awaitSuccess(result)
      assert(isInvalidRequest(expectFailure(bad)))
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - server close mid-chunked body fails the next pull with NetworkError and removes the connection") {
    withRawServer { (request, exchange) =>
      if request.path == "/truncated" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("partial")
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          observed <- client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/truncated"))) {
            response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.flatMap {
                      case Some((chunk, rest)) =>
                        rest.pull.attempt.map(outcome => (chunk.asString(Charset.UTF8), outcome))
                      case None =>
                        Eru.fail(HttpError.ProtocolError("expected first chunk", "test"))
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
          }
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (observed, next)
      }

      val ((chunk, outcome), next) = awaitSuccess(result)
      assertEquals(chunk, "partial")
      outcome match {
        case Result.Failure(_: HttpError.NetworkError) => ()
        case other => fail(s"expected NetworkError on truncated chunked body, got $other")
      }
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2, "truncated body must remove the connection")
    }
  }

  test("HttpClient - retrying the same failed scoped stream returns the same framing error without reading further") {
    withRawServer { (request, exchange) =>
      if request.path == "/sticky-framing" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("ok")
        exchange.write("ZZZ\r\n5\r\nworld\r\n0\r\n\r\n")
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          attempts <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/sticky-framing"))) { response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.flatMap {
                      case Some((chunk, rest)) =>
                        rest.pull.attempt.flatMap { firstAttempt =>
                          rest.pull.attempt.map(secondAttempt =>
                            (chunk.asString(Charset.UTF8), firstAttempt, secondAttempt)
                          )
                        }
                      case None =>
                        Eru.fail(HttpError.ProtocolError("expected first chunk", "test"))
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (attempts, next)
      }

      val ((chunk, firstAttempt, secondAttempt), next) = awaitSuccess(result)
      assertEquals(chunk, "ok")
      val firstError = expectFailure(firstAttempt)
      val secondError = expectFailure(secondAttempt)
      assert(isInvalidRequest(firstError), s"expected InvalidRequest, got $firstError")
      assertEquals(secondError, firstError)
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - retrying the same failed scoped stream returns the same raw-cap error without reading further") {
    withRawServer { (request, exchange) =>
      if request.path == "/sticky-cap" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("12345")
        exchange.write("6\r\nzzzzzz\r\n0\r\n\r\n")
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default
        .withAutomaticDecompression(false)
        .withMaxResponseBytes(10)
        .withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          attempts <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/sticky-cap"))) { response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.flatMap {
                      case Some((chunk, rest)) =>
                        rest.pull.attempt.flatMap { firstAttempt =>
                          rest.pull.attempt.map(secondAttempt =>
                            (chunk.asString(Charset.UTF8), firstAttempt, secondAttempt)
                          )
                        }
                      case None =>
                        Eru.fail(HttpError.ProtocolError("expected first chunk", "test"))
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (attempts, next)
      }

      val ((chunk, firstAttempt, secondAttempt), next) = awaitSuccess(result)
      assertEquals(chunk, "12345")
      val firstError = expectFailure(firstAttempt)
      val secondError = expectFailure(secondAttempt)
      firstError match {
        case HttpError.NetworkError(message, _) =>
          assert(message.contains("maxResponseBytes=10"), message)
        case other => fail(s"expected NetworkError maxResponseBytes, got $other")
      }
      assertEquals(secondError, firstError)
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2)
    }
  }

  test(
    "HttpClient - abandoning a stream whose server later sends a malformed chunk removes the connection without leaking the error"
  ) {
    withRawServer { (request, exchange) =>
      if request.path == "/abandon-malformed" then {
        exchange.write(chunkedHeaders)
        exchange.writeChunk("ok")
        exchange.write("ZZZ\r\n")
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          stopped <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/abandon-malformed"))) { response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.map {
                      case Some((chunk, _)) => chunk.asString(Charset.UTF8)
                      case None => ""
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (stopped, next)
      }

      val (stopped, next) = awaitSuccess(result)
      assertEquals(stopped, "ok")
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2, "abandoned response stream must remove its connection")
    }
  }

  test("HttpClient - corrupt chunked gzip fails with a Decompression failed NetworkError and removes the connection") {
    withRawServer { (request, exchange) =>
      if request.path == "/corrupt-gzip" then {
        exchange.write(
          "HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nTransfer-Encoding: chunked\r\n\r\n"
        )
        exchange.writeChunk("not gzip bytes")
        exchange.finishChunks()
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          outcome <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/corrupt-gzip"))) { response =>
              streamText(response)
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (outcome, next)
      }

      val (outcome, next) = awaitSuccess(result)
      val error = expectFailure(outcome)
      error match {
        case HttpError.NetworkError(message, _) =>
          assert(message.contains("Decompression failed"), message)
          assert(message.contains("maxDecompressedBytes="), message)
        case other => fail(s"expected Decompression failed NetworkError, got $other")
      }
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - compressed fixed stream delivers decompressed chunks before the full body and strips headers") {
    val plaintext = "fixed-gzip-stream-payload-" * 2048
    val compressed = Compression
      .compress(Bytes.fromString(plaintext, Charset.UTF8), ContentEncoding.Gzip)
      .assertSuccess
    val trailerLength = 8
    val prefixLength = compressed.length - trailerLength
    assert(prefixLength > 10, s"expected a gzip stream longer than the trailer, got ${compressed.length} bytes")
    val releaseServer = new CountDownLatch(1)
    val serverTimedOut = new AtomicBoolean(false)
    val callbackStarted = new AtomicBoolean(false)
    val firstChunkBeforeRelease = new AtomicReference[String]("")
    val capturedKind = new AtomicReference[String]("")
    val capturedContentLength = new AtomicReference[Option[Long]](Some(-1L))
    val headerEncoding = new AtomicReference[Option[String]](None)
    val headerLength = new AtomicReference[Option[String]](None)

    withRawServer { (_, exchange) =>
      exchange.write(
        s"HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: ${compressed.length}\r\n\r\n"
      )
      val prefix = java.util.Arrays.copyOfRange(compressed.unsafeArray, 0, prefixLength)
      exchange.writeBytes(prefix)
      if !releaseServer.await(2, TimeUnit.SECONDS) then serverTimedOut.set(true)
      val suffix = java.util.Arrays.copyOfRange(compressed.unsafeArray, prefixLength, compressed.length)
      exchange.writeBytes(suffix)
    } { server =>
      val result = runGuarded(HttpClientConfig.default) { client =>
        client.withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/fixed-gz"))) { response =>
          capturedKind.set(response.body.getClass.getSimpleName)
          headerEncoding.set(response.headers.getFirst(HeaderNames.ContentEncoding).map(_.value))
          headerLength.set(response.headers.getFirst(HeaderNames.ContentLength).map(_.value))
          response.body match {
            case streamBody: Body.Stream =>
              capturedContentLength.set(streamBody.contentLength)
              streamBody.chunks.flatMap { stream =>
                stream.pull.flatMap {
                  case Some((chunk, rest)) =>
                    callbackStarted.set(true)
                    firstChunkBeforeRelease.set(chunk.asString(Charset.UTF8))
                    releaseServer.countDown()
                    rest.toBytes.map(restBytes => chunk.asString(Charset.UTF8) + restBytes.asString(Charset.UTF8))
                  case None =>
                    releaseServer.countDown()
                    Eru.fail(HttpError.ProtocolError("expected a decompressed chunk before release", "test"))
                }
              }
            case other =>
              releaseServer.countDown()
              Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
          }
        }
      }

      assertEquals(awaitSuccess(result), plaintext)
      assert(
        !serverTimedOut.get(),
        "server latch expired, so the decompressed stream did not run before the rest arrived"
      )
      assert(callbackStarted.get(), "callback did not receive decompressed data before the full body arrived")
      assert(firstChunkBeforeRelease.get().nonEmpty, "expected a non-empty first decompressed chunk")
      assert(
        plaintext.startsWith(firstChunkBeforeRelease.get()),
        "first decompressed chunk must be a prefix of the body"
      )
      assertEquals(capturedKind.get(), "Stream")
      assertEquals(capturedContentLength.get(), None)
      assertEquals(headerEncoding.get(), None)
      assertEquals(headerLength.get(), None)
    }
  }

  test("HttpClient - compressed fixed stream over maxDecompressedBytes fails with the decompression cap shape") {
    val plain = Bytes.fromArray(Array.fill[Byte](128 * 1024)('x'.toByte))
    val compressed = Compression.compress(plain, ContentEncoding.Gzip).assertSuccess
    val capturedKind = new AtomicReference[String]("")
    val capturedContentLength = new AtomicReference[Option[Long]](Some(-1L))
    val headerEncoding = new AtomicReference[Option[String]](None)
    val headerLength = new AtomicReference[Option[String]](None)

    withRawServer { (request, exchange) =>
      if request.path == "/fixed-bomb" then {
        exchange.write(
          s"HTTP/1.1 200 OK\r\nContent-Encoding: gzip\r\nContent-Length: ${compressed.length}\r\n\r\n"
        )
        exchange.writeBytes(compressed.unsafeArray)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default
        .withMaxDecompressedBytes(64L * 1024)
        .withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          streamOutcome <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/fixed-bomb"))) { response =>
              capturedKind.set(response.body.getClass.getSimpleName)
              headerEncoding.set(response.headers.getFirst(HeaderNames.ContentEncoding).map(_.value))
              headerLength.set(response.headers.getFirst(HeaderNames.ContentLength).map(_.value))
              response.body match {
                case streamBody: Body.Stream =>
                  capturedContentLength.set(streamBody.contentLength)
                  streamText(response)
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (streamOutcome, next)
      }

      val (streamOutcome, next) = awaitSuccess(result)
      val error = expectFailure(streamOutcome)
      error match {
        case HttpError.NetworkError(message, _) =>
          assert(message.contains("maxDecompressedBytes=65536"), message)
          assert(message.contains("Decompression failed"), message)
        case other => fail(s"expected decompression NetworkError, got $other")
      }
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(capturedKind.get(), "Stream")
      assertEquals(capturedContentLength.get(), None)
      assertEquals(headerEncoding.get(), None)
      assertEquals(headerLength.get(), None)
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - truncated fixed body delivers earlier chunk then fails NetworkError and removes the connection") {
    withRawServer { (request, exchange) =>
      if request.path == "/truncated-fixed" then {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\npartial")
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          observed <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/truncated-fixed"))) { response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.flatMap {
                      case Some((chunk, rest)) =>
                        rest.pull.attempt.map(outcome => (chunk.asString(Charset.UTF8), outcome))
                      case None =>
                        Eru.fail(HttpError.ProtocolError("expected first chunk", "test"))
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (observed, next)
      }

      val ((chunk, outcome), next) = awaitSuccess(result)
      assertEquals(chunk, "partial")
      outcome match {
        case Result.Failure(_: HttpError.NetworkError) => ()
        case other => fail(s"expected NetworkError on truncated fixed body, got $other")
      }
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2, "truncated fixed body must remove the connection")
    }
  }

  test("HttpClient - timeout during a fixed stream pull propagates TimeoutError and releases the permit") {
    val firstChunk = new AtomicReference[String]("")
    val serverObservedClose = new AtomicBoolean(false)

    withRawServer { (request, exchange) =>
      if request.path == "/stall-fixed" then {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\npart")
        serverObservedClose.set(exchange.awaitClientClose(2000))
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.copy(requestTimeout = 200.millis).withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          streamOutcome <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/stall-fixed"))) { response =>
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.flatMap {
                      case Some((chunk, rest)) =>
                        firstChunk.set(chunk.asString(Charset.UTF8))
                        rest.pull.flatMap {
                          case None => Eru.succeed("unexpected-completion")
                          case Some(_) => Eru.fail(HttpError.ProtocolError("unexpected chunk after stall", "test"))
                        }
                      case None => Eru.fail(HttpError.ProtocolError("expected first chunk", "test"))
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (streamOutcome, next)
      }

      val (streamOutcome, next) = awaitSuccess(result)
      val timeoutError = expectFailure(streamOutcome)
      assert(isTimeoutError(timeoutError), s"expected TimeoutError, got $timeoutError")
      assertEquals(firstChunk.get(), "part")
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assert(serverObservedClose.get(), "fixed stream timeout should remove and close the connection")
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - early return without consuming a fixed stream closes the connection and releases the permit") {
    val callbackCount = callbacks()
    val serverObservedClose = new AtomicBoolean(false)

    withRawServer { (request, exchange) =>
      if request.path == "/held-fixed" then {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 10\r\n\r\npartial")
        serverObservedClose.set(exchange.awaitClientClose(2000))
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          first <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/held-fixed"))) { _ =>
              callbackCount.incrementAndGet()
              Eru.succeed("returned-early")
            }
            .attempt
          second <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assertEquals(callbackCount.get(), 1)
      assertEquals(expectSuccess(first), "returned-early")
      assertEquals(expectSuccess(second).status, StatusCode.Ok)
      assert(serverObservedClose.get(), "server should observe the connection close on fixed early return")
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - early return after one fixed chunk closes the connection and releases the permit") {
    val callbackCount = callbacks()
    val serverObservedClose = new AtomicBoolean(false)

    withRawServer { (request, exchange) =>
      if request.path == "/held-fixed-chunk" then {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 20\r\n\r\npartial")
        serverObservedClose.set(exchange.awaitClientClose(2000))
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          first <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/held-fixed-chunk"))) { response =>
              callbackCount.incrementAndGet()
              response.body match {
                case streamBody: Body.Stream =>
                  streamBody.chunks.flatMap { stream =>
                    stream.pull.map {
                      case Some((chunk, _)) => chunk.asString(Charset.UTF8)
                      case None => ""
                    }
                  }
                case other => Eru.fail(HttpError.ProtocolError(s"expected Body.Stream, got $other", "test"))
              }
            }
            .attempt
          second <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assertEquals(callbackCount.get(), 1)
      assertEquals(expectSuccess(first), "partial")
      assertEquals(expectSuccess(second).status, StatusCode.Ok)
      assert(serverObservedClose.get(), "server should observe the connection close after one fixed chunk")
      assertEquals(server.connections, 2)
    }
  }

  test("HttpClient - Connection: close removes the connection even after clean fixed consumption") {
    withRawServer { (request, exchange) =>
      if request.path == "/close-fixed" then {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 7\r\nConnection: close\r\n\r\nclosing")
        exchange.setCloseAfterResponse(true)
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          first <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/close-fixed"))) {
              streamText
            }
            .attempt
          second <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (first, second)
      }

      val (first, second) = awaitSuccess(result)
      assertEquals(expectSuccess(first), "closing")
      assertEquals(expectSuccess(second).status, StatusCode.Ok)
      assertEquals(server.connections, 2, "Connection: close must not return the fixed connection to the pool")
    }
  }

  test("HttpClient - extra bytes after a clean fixed body remove the connection and fail with ProtocolError") {
    withRawServer { (request, exchange) =>
      if request.path == "/extra-fixed" then {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nbodyJUNK")
      } else {
        exchange.write("HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nok")
      }
    } { server =>
      val config = HttpClientConfig.default.withMaxConnections(1)
      val result = runGuarded(config) { client =>
        for {
          extra <- client
            .withStreamingResponse(Request.get(uri(s"http://localhost:${server.port}/extra-fixed"))) { response =>
              streamText(response)
            }
            .attempt
          next <- client.send(Request.get(uri(s"http://localhost:${server.port}/ok"))).attempt
        } yield (extra, next)
      }

      val (extra, next) = awaitSuccess(result)
      val error = expectFailure(extra)
      assert(isProtocolError(error))
      assert(error.message.contains("Unexpected bytes after the response body"), error.message)
      assertEquals(expectSuccess(next).status, StatusCode.Ok)
      assertEquals(server.connections, 2)
    }
  }

  private def tlsServerConfig: HttpServerConfig =
    HttpServerConfig.localhost
      .withPort(0)
      .withTls(
        TlsConfig.default.copy(
          keyStorePath = Some(keystorePath.toString),
          keyStorePassword = Some(keystorePassword)
        )
      )
      .copy(enableHttp2 = true, acceptorThreads = 1)

  test("HttpClient - HTTP/2 ALPN rejects before use and releases the connection for a later normal send") {
    val handler: RequestHandler = req =>
      if req.version == HttpVersion.HTTP_2_0 then Eru.succeed(Response.ok(Body.text("ok-h2")))
      else {
        val stream = ChunkStream.fromString("ok-http1")
        Eru.succeed(Response(StatusCode.Ok, Headers.empty, Body.Stream(Eru.succeed(stream), None)))
      }

    val baseConfig = HttpClientConfig.default.withTls(TlsConfig.insecure).withMaxConnections(1)
    val result = HttpServer
      .scoped(tlsServerConfig)(handler) { server =>
        for {
          address <- server.start
          targetUri <- parseUri(s"https://${address.host}:${address.port}/status")
          outcome <- HttpClient.scoped(baseConfig) { client =>
            for {
              rejected <- client
                .withStreamingResponse(Request.get(targetUri)) { response =>
                  streamText(response)
                }
                .attempt
              normal <- client.send(Request.get(targetUri)).attempt
            } yield (rejected, normal)
          }
        } yield outcome
      }
      .assertSuccess

    val (rejected, normal) = result
    val error = expectFailure(rejected)
    error match {
      case HttpError.InvalidRequest(InvalidRequest(reason, _)) =>
        assert(reason.contains("HTTP/2"), reason)
        assert(reason.contains("HTTP/1.1"), reason)
      case other => fail(s"expected InvalidRequest HTTP/2 rejection, got $other")
    }
    normal match {
      case Result.Success(response) =>
        assertEquals(response.status, StatusCode.Ok)
        assertEquals(response.version, HttpVersion.HTTP_2_0)
      case Result.Failure(e) => fail(s"subsequent normal send failed: $e")
    }
  }

  test("HttpClient - HTTPS HTTP/1.1 streaming works when enableHttp2 is false") {
    val handler: RequestHandler = _ =>
      Eru.succeed(
        Response(
          StatusCode.Ok,
          Headers.empty,
          Body.Stream(Eru.succeed(ChunkStream.fromString("tls-http1-stream")), None)
        )
      )

    val config = HttpClientConfig.default
      .withTls(TlsConfig.insecure)
      .copy(enableHttp2 = false)
      .withMaxConnections(1)
    val result = HttpServer
      .scoped(tlsServerConfig)(handler) { server =>
        for {
          address <- server.start
          targetUri <- parseUri(s"https://${address.host}:${address.port}/stream")
          response <- HttpClient.scoped(config) { client =>
            client.withStreamingResponse(Request.get(targetUri)) { finalResponse =>
              streamText(finalResponse).map(body => (finalResponse.status, finalResponse.version, body))
            }
          }
        } yield response
      }
      .assertSuccess

    val (status, version, body) = result
    assertEquals(status, StatusCode.Ok)
    assertEquals(version, HttpVersion.HTTP_1_1)
    assertEquals(body, "tls-http1-stream")
  }
}
