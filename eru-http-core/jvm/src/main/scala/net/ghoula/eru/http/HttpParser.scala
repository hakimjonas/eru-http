package net.ghoula.eru.http

import java.nio.channels.{ReadableByteChannel, SocketChannel}

import net.ghoula.eru.*

/** HTTP/1.1 Parser for requests and responses.
  *
  * Implements RFC 9112 (HTTP/1.1) parsing using blocking NIO. Designed to work efficiently with
  * Eru's Virtual Threads.
  */
object HttpParser {

  private val SP = " "
  private val COLON = ":"
  private val MAX_HEADERS_SIZE = 64 * 1024

  /** Cap on interim (1xx) responses a server may send before the final response. */
  private val MaxInterimResponses = 10

  /** Pre-parsed header names for the most common HTTP headers, interned once so the header-name
    * lookup avoids per-request allocation.
    */
  private val commonHeaderNames = Set(
    "content-length",
    "content-type",
    "connection",
    "host",
    "user-agent",
    "accept",
    "accept-encoding",
    "transfer-encoding",
    "date",
    "server",
    "cache-control",
    "expires",
    "last-modified",
    "etag",
    "location",
    "set-cookie",
    "cookie",
    "authorization"
  ).map(h =>
    h.toLowerCase(java.util.Locale.ROOT) -> h
      .split("-")
      .map(part => part.head.toUpper.toString + part.tail)
      .mkString("-")
  ).toMap

  /** Parse an HTTP request from a socket channel.
    *
    * @param socket
    *   The socket channel to read from (must be in blocking mode)
    * @return
    *   An Eru effect containing the parsed request
    */
  def parseRequest(socket: SocketChannel): Eru[HttpError, Request[Body]] = {
    val reader = new BufferedSocketReader(socket)
    parseRequest(reader)
  }

  /** Parse an HTTP request from a BufferedSocketReader.
    *
    * This overload allows reusing a BufferedSocketReader across multiple requests on the same
    * connection (HTTP keep-alive), which avoids allocating a new 8KB direct ByteBuffer per request.
    *
    * Per RFC 9112 Section 3.2.2, an absolute-form request-target overrides the received Host header
    * with the target's authority so every downstream consumer sees one consistent authority; a
    * missing Host is left missing and rejected by request validation.
    *
    * @param reader
    *   The buffered socket reader to read from
    * @param maxBodySize
    *   Maximum allowed body size in bytes. Requests with Content-Length exceeding this fail with
    *   HttpError.PayloadTooLarge *before* allocating any body buffer. Default Int.MaxValue (no
    *   limit) preserves backwards compatibility for callers that don't opt in.
    * @return
    *   An Eru effect containing the parsed request
    */
  def parseRequest(
    reader: BufferedSocketReader,
    maxBodySize: Int = Int.MaxValue,
    onHeaders: Headers => Eru[HttpError, Unit] = _ => Eru.unit
  ): Eru[HttpError, Request[Body]] = {
    for {
      requestLine <- readLineBuffered(reader)
      (method, uri, version, isAbsoluteForm) <- parseRequestLine(requestLine)
      headers <- readHeadersBuffered(reader)
      _ <- validateRequestFramingHeaders(headers)
      // Interim hook: the server writes 100 Continue here when the request asks for it, BEFORE
      // the body read blocks waiting for content the client is withholding until it sees 100.
      _ <- onHeaders(headers)
      // The header-phase read deadline stays active through the body read as well (a Content-Length
      // body is read eagerly here), so a client that stalls mid-body hits the same deadline. The
      // caller lowers it to the body-phase deadline (or 0) once this effect returns.
      effectiveHeaders <-
        if isAbsoluteForm && headers.contains(HeaderNames.Host) then overrideHostFromTarget(headers, uri)
        else Eru.succeed(headers)
      body <- readBodyBuffered(reader, effectiveHeaders, maxBodySize, streamFixedBodies = false)
      // Body acquisition done: the request is fully framed. Lazy chunked pulls happen after this
      // effect returns, driven by the handler — the caller sets the body-phase deadline for them.
      _ <- Eru.effect(reader.readTimeoutMillis = 0).mapError(e => HttpError.NetworkError(e.getMessage, Some(e)))
    } yield Request(method, uri, effectiveHeaders, body, version)
  }

  /** Replace the Host header with the request-target's authority (RFC 9112 Section 3.2.2).
    *
    * Host = uri-host [ ":" port ], with the scheme default port omitted. The presence requirement
    * (and the duplicate-Host rejection) is enforced earlier by `validateRequestFramingHeaders`;
    * this only overrides the value.
    */
  private def overrideHostFromTarget(headers: Headers, uri: Uri): Eru[HttpError, Headers] = {
    val authority = uri.authority.map(a => Uri.hostHeader(uri.scheme, a.host, a.port.map(_.value)))

    authority match {
      case Some(hostValue) =>
        headers
          .set(HeaderNames.Host, hostValue)
          .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid Host header: $e", "RFC 9110")))
      case None =>
        Eru.succeed(headers)
    }
  }

  /** Reject smuggling-class header combinations before reading the body.
    *
    *   - `Content-Length` + `Transfer-Encoding` present together → 400 (RFC 9112 §6.1).
    *   - `Content-Length` or `Transfer-Encoding` or `Host` appears more than once → 400 (RFC 9112
    *     §6.2, §6.1, RFC 9110 §7.2). Even equal-value duplicates are rejected — different parsers
    *     disagree on how to collapse them, which is precisely the shape smugglers exploit.
    *   - A single `Content-Length` header whose value contains a comma (a joined list like `10, 10`
    *     or `10, 20`) → 400. Rejected regardless of whether the joined values agree, for the same
    *     parser-divergence reason.
    */
  private def validateRequestFramingHeaders(headers: Headers): Eru[HttpError, Unit] = {
    def reject(msg: String, rfc: String): Eru[HttpError, Unit] =
      Eru.fail(HttpError.InvalidRequest(InvalidRequest(msg, rfc)))

    val cl = headers.get(HeaderNames.ContentLength).getOrElse(Nil)
    val te = headers.get(HeaderNames.TransferEncoding).getOrElse(Nil)
    val host = headers.get(HeaderNames.Host).getOrElse(Nil)

    (cl, te, host) match {
      case (_ :: _, _ :: _, _) =>
        reject("Content-Length and Transfer-Encoding are mutually exclusive", "RFC 9112 Section 6.1")
      case (_ :: _ :: _, _, _) =>
        reject("Duplicate Content-Length header", "RFC 9112 Section 6.2")
      case (_, _ :: _ :: _, _) =>
        reject("Duplicate Transfer-Encoding header", "RFC 9112 Section 6.1")
      case (_, _, _ :: _ :: _) =>
        reject("Duplicate Host header", "RFC 9110 Section 7.2")
      case (only :: Nil, Nil, _) if only.value.contains(',') =>
        reject("Comma-separated Content-Length values are not accepted", "RFC 9112 Section 6.2")
      case _ =>
        Eru.unit
    }
  }

  /** Parse an HTTP response from a socket channel.
    *
    * This creates a fresh reader with no body cap and no read timeout (`maxBodySize =
    * Int.MaxValue`, `requestMethod = None`, `readTimeoutMillis = 0`). For a public handle with an
    * explicit body cap, optional request method, per-read timeout, and reader reuse across
    * responses, use `ResponseReader`.
    *
    * Raw parser contract: this method parses HTTP/1.1 message framing only and does not call
    * `Response.validate`. Callers that need RFC 9110 validation must call `Response.validate`
    * explicitly.
    *
    * @param socket
    *   The socket channel to read from (must be in blocking mode)
    * @return
    *   An Eru effect containing the parsed response
    */
  def parseResponse(socket: SocketChannel): Eru[HttpError, Response[Body]] = {
    val reader = new BufferedSocketReader(socket)
    parseResponseWithReader(reader)
  }

  /** Parse an HTTP response using an existing reader (for connection pooling).
    *
    * `BufferedSocketReader` is package-internal; public callers use `ResponseReader`, which wraps
    * this method, exposes the body cap and optional request method, and forwards the per-read
    * timeout to the reader. This allows reusing the reader across responses to avoid allocation
    * overhead.
    *
    * `maxBodySize` bounds the response body in bytes: a `Content-Length` over the cap fails with
    * `HttpError.PayloadTooLarge` before reading or allocating the body, and a chunked response
    * returns `Body.Stream` whose pulls enforce the cumulative cap through `ChunkStream.Fail`. The
    * reader's `readTimeoutMillis` is a per-read socket-level deadline in milliseconds (0 disables
    * it) for the status line, headers, fixed body, and later stream pulls; expiry surfaces as
    * `HttpError.TimeoutError`. The timeout leaves the channel open, but a timed-out response is not
    * at a message boundary, so callers must close or discard the connection and must not reset or
    * reuse the reader.
    *
    * Reset the reader between complete responses only, after a fixed body is fully read, a fixed
    * streaming body is consumed to clean `None`, or a chunked `Body.Stream` has been fully consumed
    * through its terminating chunk and trailers. `reset()` preserves unread buffered bytes for the
    * next response and does not change the timeout. The caller owns the reader and channel.
    * [[parseResponseWithReaderStreaming]] is the additive opt-in that returns fixed
    * `Content-Length` bodies as live streams; this method keeps the materializing default.
    *
    * Raw parser contract: this method parses HTTP/1.1 message framing only and does not call
    * `Response.validate`. Callers that need RFC 9110 validation must call `Response.validate`
    * explicitly.
    *
    * @param reader
    *   The buffered socket reader to use
    * @param maxBodySize
    *   Maximum allowed body size in bytes; exactly `maxBodySize` is accepted and `maxBodySize + 1`
    *   fails with `HttpError.PayloadTooLarge`. Defaults to `Int.MaxValue`.
    * @param requestMethod
    *   Request method, used to treat HEAD responses as bodyless; 204 and 304 are always bodyless.
    *   Defaults to `None`.
    * @return
    *   An Eru effect containing the parsed response
    */
  def parseResponseWithReader(
    reader: BufferedSocketReader,
    maxBodySize: Int = Int.MaxValue,
    requestMethod: Option[Method] = None
  ): Eru[HttpError, Response[Body]] =
    parseResponseWithReaderImpl(reader, maxBodySize, requestMethod, streamFixedBodies = false)

  /** Parse an HTTP response using an existing reader, returning fixed `Content-Length` bodies as
    * live [[Body.Stream]] values instead of materializing them.
    *
    * The framing checks, duplicate `Content-Length` rejection, `Transfer-Encoding` precedence and
    * conflict rejection, invalid or negative `Content-Length` rejection, bodyless HEAD/204/304
    * handling, `Content-Length: 0` handling, and declared-length cap check are the same as
    * [[parseResponseWithReader]]. A non-zero declared length within `maxBodySize` returns after the
    * status line and headers with `Body.Stream` whose `contentLength` is `Some(declared)` and
    * `mediaType` is `None`, without reading the body during parse.
    *
    * Each stream pull reads at most a bounded chunk of currently available bytes, decrements the
    * remaining declared length, returns `None` only after exactly the declared bytes are delivered,
    * and caches a terminal failure per stream step. A socket timeout during a pull fails with
    * `HttpError.TimeoutError`; EOF or another I/O failure before the declared length fails with
    * `HttpError.NetworkError`. The stream never reads past the declared length, so bytes belonging
    * to a following response stay buffered for `reset()` and the next parse.
    *
    * Raw parser contract: this method parses HTTP/1.1 message framing only and does not call
    * `Response.validate`. Callers that need RFC 9110 validation must call `Response.validate`
    * explicitly.
    *
    * @param reader
    *   the buffered socket reader to use
    * @param maxBodySize
    *   maximum allowed body size in bytes; a declared length above the cap fails with
    *   `HttpError.PayloadTooLarge` before any body read or allocation
    * @param requestMethod
    *   request method, used to treat HEAD responses as bodyless; 204 and 304 are always bodyless
    * @return
    *   an Eru effect containing the parsed response
    */
  def parseResponseWithReaderStreaming(
    reader: BufferedSocketReader,
    maxBodySize: Int = Int.MaxValue,
    requestMethod: Option[Method] = None
  ): Eru[HttpError, Response[Body]] =
    parseResponseWithReaderImpl(reader, maxBodySize, requestMethod, streamFixedBodies = true)

  private def parseResponseWithReaderImpl(
    reader: BufferedSocketReader,
    maxBodySize: Int,
    requestMethod: Option[Method],
    streamFixedBodies: Boolean
  ): Eru[HttpError, Response[Body]] = {
    def readFinal(interimSeen: Int): Eru[HttpError, Response[Body]] =
      for {
        statusLine <- readLineBuffered(reader)
        (version, status, _) <- parseStatusLine(statusLine)
        headers <- readHeadersBuffered(reader)
        response <-
          if status.isInformational && status.value != 101 then {
            // RFC 9110 Section 15.2: interim responses precede the final one. 101 switches
            // protocols and is not followed by a normal response on this connection.
            if interimSeen >= MaxInterimResponses then
              Eru.fail(
                HttpError.ProtocolError(
                  s"Too many interim responses (more than $MaxInterimResponses) before the final response",
                  "RFC 9110 Section 15.2"
                )
              )
            else readFinal(interimSeen + 1)
          } else if isBodyless(requestMethod, status) then {
            Eru.succeed(Response(status, headers, Body.Empty, version))
          } else {
            readBodyBuffered(reader, headers, maxBodySize, streamFixedBodies)
              .map(body => Response(status, headers, body, version))
          }
      } yield response

    readFinal(0)
  }

  /** RFC 9110 Section 6.4.1: a HEAD response, 204, and 304 never carry a body, regardless of
    * Content-Length or Transfer-Encoding.
    */
  private def isBodyless(requestMethod: Option[Method], status: StatusCode): Boolean =
    requestMethod.contains(Method.HEAD) || status.value == 204 || status.value == 304

  /** Parse HTTP request line: "GET /path HTTP/1.1"
    *
    * RFC 9112 Section 3: request-line = method SP request-target SP HTTP-version CRLF
    */
  private def parseRequestLine(line: String): Eru[HttpError, (Method, Uri, HttpVersion, Boolean)] = {
    val parts = line.split(SP, 3)
    if parts.length != 3 then {
      Eru.fail(
        HttpError.InvalidRequest(
          InvalidRequest(
            s"Invalid request line: expected 'METHOD URI VERSION', got: $line",
            "RFC 9112 Section 3"
          )
        )
      )
    } else {
      for {
        method <- Method.parse(parts(0)).mapError(HttpError.InvalidMethod.apply)
        uri <- Uri.parse(parts(1)).mapError(HttpError.InvalidUri.apply)
        version <- parseHttpVersion(parts(2))
      } yield (method, uri, version, uri.scheme.isDefined)
    }
  }

  /** Parse HTTP status line: "HTTP/1.1 200 OK"
    *
    * RFC 9112 Section 4: status-line = HTTP-version SP status-code SP [ reason-phrase ] CRLF
    */
  private def parseStatusLine(line: String): Eru[HttpError, (HttpVersion, StatusCode, String)] = {
    val parts = line.split(SP, 3)
    if parts.length < 2 then {
      Eru.fail(
        HttpError.InvalidResponse(
          InvalidResponse(
            s"Invalid status line: expected 'VERSION CODE [REASON]', got: $line",
            "RFC 9112 Section 4"
          )
        )
      )
    } else {
      for {
        version <- parseHttpVersion(parts(0))
        statusCode <- parts(1).toIntOption match {
          case Some(code) => StatusCode(code).mapError(HttpError.InvalidStatusCode.apply)
          case None =>
            Eru.fail(
              HttpError.InvalidResponse(
                InvalidResponse(s"Non-numeric status code: ${parts(1)}", "RFC 9112 Section 4")
              )
            )
        }
        reason = if parts.length == 3 then parts(2) else ""
      } yield (version, statusCode, reason)
    }
  }

  /** Parse HTTP version string: "HTTP/1.1" or "HTTP/1.0"
    */
  private def parseHttpVersion(versionStr: String): Eru[HttpError, HttpVersion] = {
    versionStr match {
      case "HTTP/1.0" => Eru.succeed(HttpVersion.HTTP_1_0)
      case "HTTP/1.1" => Eru.succeed(HttpVersion.HTTP_1_1)
      case "HTTP/2.0" => Eru.succeed(HttpVersion.HTTP_2_0)
      case other =>
        Eru.fail(
          HttpError.InvalidRequest(
            InvalidRequest(
              s"Unsupported HTTP version: $other (expected HTTP/1.0 or HTTP/1.1)",
              "RFC 9112 Section 2.3"
            )
          )
        )
    }
  }

  /** Read a line using buffered reader (high performance version)
    */
  private def readLineBuffered(reader: BufferedSocketReader): Eru[HttpError, String] =
    Eru.effect {
      reader.readLine()
    }.mapError {
      case e: java.io.EOFException =>
        HttpError.NetworkError(s"Connection closed: ${e.getMessage}", Some(e))
      // The reader's socket-level read deadline (readHeaderTimeout / idleTimeout) fired. Typed
      // distinctly so the request loop can answer 408 while the channel is still open.
      case e: java.net.SocketTimeoutException =>
        HttpError.TimeoutError(s"Request timeout: ${e.getMessage}")
      case _: MalformedLineException =>
        HttpError.InvalidRequest(InvalidRequest("Bare LF line ending", "RFC 9112 Section 2.2"))
      case e: Exception =>
        HttpError.NetworkError(s"Error reading line: ${e.getMessage}", Some(e))
    }

  /** Read HTTP headers until empty line (\r\n\r\n) - buffered version
    *
    * RFC 9112 Section 5: header-field = field-name ":" OWS field-value OWS
    */
  private def readHeadersBuffered(reader: BufferedSocketReader): Eru[HttpError, Headers] = {
    def loop(
      pairs: List[(String, HeaderValue)],
      bytesRead: Int
    ): Eru[HttpError, List[(String, HeaderValue)]] = {
      if bytesRead > MAX_HEADERS_SIZE then {
        Eru.fail(
          HttpError.InvalidRequest(
            InvalidRequest(
              s"Headers too large (max $MAX_HEADERS_SIZE bytes)",
              "RFC 9112 Section 2.3"
            )
          )
        )
      } else {
        readLineBuffered(reader).flatMap { line =>
          if line.isEmpty then {
            Eru.succeed(pairs.reverse)
          } else {
            parseHeaderLine(line).flatMap { case (name, value) =>
              HeaderName
                .parse(name)
                .mapError(e => HttpError.InvalidRequest(InvalidRequest(s"Invalid header: $e", "RFC 9110 Section 5.5")))
                .flatMap { _ =>
                  HeaderValue
                    .parse(value)
                    .mapError(e =>
                      HttpError.InvalidRequest(InvalidRequest(s"Invalid header: $e", "RFC 9110 Section 5.5"))
                    )
                    .flatMap { hv =>
                      loop((name, hv) :: pairs, bytesRead + line.length + 2)
                    }
                }
            }
          }
        }
      }
    }

    loop(List.empty, 0).map(Headers.fromValidatedPairs)
  }

  /** Parse a single header line: "Content-Type: application/json"
    *
    * Uses pre-parsed header names for common headers to avoid allocations.
    */
  private def parseHeaderLine(line: String): Eru[HttpError, (String, String)] = {
    val colonIndex = line.indexOf(COLON)
    if line.nonEmpty && (line.charAt(0) == ' ' || line.charAt(0) == '\t') then {
      Eru.fail(
        HttpError.InvalidRequest(
          InvalidRequest(
            "Obsolete line folding",
            "RFC 9112 Section 5.2"
          )
        )
      )
    } else if colonIndex <= 0 then {
      Eru.fail(
        HttpError.InvalidRequest(
          InvalidRequest(
            s"Invalid header line (missing colon): $line",
            "RFC 9112 Section 5"
          )
        )
      )
    } else {
      val rawName = line.substring(0, colonIndex)
      val value = line.substring(colonIndex + 1).trim

      if rawName.isEmpty || rawName.exists(c => c == ' ' || c == '\t') then {
        Eru.fail(
          HttpError.InvalidRequest(
            InvalidRequest(
              "Whitespace between header field name and colon",
              "RFC 9112 Section 5.1"
            )
          )
        )
      } else {
        val name = commonHeaderNames.getOrElse(rawName.toLowerCase(java.util.Locale.ROOT), rawName)
        Eru.succeed((name, value))
      }
    }
  }

  /** Read message body based on Content-Length or Transfer-Encoding - buffered version
    *
    * RFC 9112 Section 6: Message body determined by:
    *   1. Transfer-Encoding: chunked
    *   2. Content-Length header
    *   3. Connection close (for responses only)
    */
  private def readBodyBuffered(
    reader: BufferedSocketReader,
    headers: Headers,
    maxBodySize: Int,
    streamFixedBodies: Boolean
  ): Eru[HttpError, Body] = {
    val contentLengths = headers.get(HeaderNames.ContentLength).getOrElse(Nil)
    val transferEncodings = headers.get(HeaderNames.TransferEncoding).getOrElse(Nil)

    if contentLengths.size > 1 then
      Eru.fail(
        HttpError.ProtocolError(
          s"Multiple Content-Length values: ${contentLengths.map(_.value).mkString(", ")}",
          "RFC 9112 Section 6.3"
        )
      )
    else if transferEncodings.nonEmpty then {
      val codings = transferEncodings.flatMap(
        _.value.split(",").map(_.trim.toLowerCase(java.util.Locale.ROOT)).filter(_.nonEmpty)
      )

      // RFC 9112 Section 6.1: Transfer-Encoding overrides Content-Length, and a message with both
      // is suspect. This client supports exactly one coding, chunked; anything else would leave the
      // body length undetermined, and a Content-Length alongside it is a request-smuggling shape.
      if codings != List("chunked") then
        Eru.fail(
          HttpError.ProtocolError(
            s"Unsupported Transfer-Encoding: ${transferEncodings.map(_.value).mkString(", ")}; only chunked is supported",
            "RFC 9112 Section 6.1"
          )
        )
      else if contentLengths.nonEmpty then
        Eru.fail(
          HttpError.ProtocolError(
            "Both Transfer-Encoding and Content-Length are present",
            "RFC 9112 Section 6.1"
          )
        )
      else readChunkedBodyBuffered(reader, maxBodySize)
    } else
      contentLengths.headOption match {
        case Some(cl) =>
          parseContentLength(cl.value).flatMap { length =>
            if length == 0 then {
              Eru.succeed(Body.Empty)
            } else if length > maxBodySize.toLong then {
              Eru.fail(HttpError.PayloadTooLarge(length, maxBodySize))
            } else if streamFixedBodies then {
              val chunkStream = createFixedChunkStream(reader, length)
              Eru.succeed(
                Body.Stream(
                  chunks = Eru.succeed(chunkStream),
                  contentLength = Some(length),
                  mediaType = None
                )
              )
            } else {
              Eru.effect {
                val bytes = reader.readBytes(length.toInt)
                Body.Binary(Bytes.fromArray(bytes), None): Body
              }.mapError {
                // The reader's socket-level deadline fired mid-body: typed so the request loop
                // can answer 408 while the channel is still open.
                case e: java.net.SocketTimeoutException =>
                  HttpError.TimeoutError(s"Request body timeout: ${e.getMessage}")
                case e: Exception =>
                  HttpError.NetworkError(s"Error reading body: ${e.getMessage}", Some(e))
              }
            }
          }

        case None =>
          Eru.succeed(Body.Empty)
      }
  }

  /** Parse Content-Length value, rejecting invalid or negative values. */
  private def parseContentLength(value: String): Eru[HttpError, Long] =
    if value.isEmpty || !value.forall(c => c >= '0' && c <= '9') then {
      Eru.fail(
        HttpError.InvalidRequest(InvalidRequest(s"Invalid Content-Length: $value", "RFC 9110 Section 8.6"))
      )
    } else {
      Eru
        .effect(value.toLong)
        .mapError { case _: NumberFormatException =>
          HttpError.InvalidRequest(InvalidRequest(s"Invalid Content-Length: $value", "RFC 9110 Section 8.6"))
        }
        .flatMap { length =>
          if length < 0 then
            Eru.fail(
              HttpError.InvalidRequest(InvalidRequest(s"Negative Content-Length: $length", "RFC 9110 Section 8.6"))
            )
          else Eru.succeed(length)
        }
    }

  /** Maximum bytes allocated and returned by one fixed-length body stream pull. */
  private val FixedBodyChunkSize: Int = 8192

  /** Creates a ChunkStream that lazily reads a fixed `Content-Length` body from a
    * BufferedSocketReader without materializing it.
    *
    * Each pull reads up to `FixedBodyChunkSize` bytes currently available from the reader, bounded
    * by the remaining declared length, and returns as soon as at least one byte is available. The
    * stream never reads past the declared length and returns `None` only after exactly the declared
    * bytes have been delivered. A terminal failure is cached per stream step so pulling the same
    * failed stream value again returns the same `HttpError` without reading more bytes.
    */
  private def createFixedChunkStream(
    reader: BufferedSocketReader,
    remaining: Long
  ): ChunkStream = {
    val terminalFailure = new java.util.concurrent.atomic.AtomicReference[Option[HttpError]](None)
    ChunkStream.eval {
      Eru.defer {
        terminalFailure.get() match {
          case Some(error) =>
            Eru.succeed(ChunkStream.fail(error))
          case None if remaining <= 0L =>
            Eru.succeed(ChunkStream.Empty)
          case None =>
            val toRead = math.min(remaining, FixedBodyChunkSize.toLong).toInt
            Eru
              .effect(reader.readUpTo(toRead))
              .mapError {
                case e: java.net.SocketTimeoutException =>
                  HttpError.TimeoutError(s"Request body timeout: ${e.getMessage}")
                case e: Throwable =>
                  HttpError.NetworkError(s"Error reading body: ${e.getMessage}", Some(e))
              }
              .attempt
              .map {
                case Result.Success(bytes) =>
                  val nextRemaining = remaining - bytes.length.toLong
                  val chunk = Chunk.fromBytes(Bytes.fromArray(bytes))
                  if nextRemaining <= 0L then ChunkStream.single(chunk)
                  else ChunkStream.single(chunk) ++ createFixedChunkStream(reader, nextRemaining)
                case Result.Failure(error) =>
                  terminalFailure.compareAndSet(None, Some(error)): Unit
                  ChunkStream.fail(terminalFailure.get().getOrElse(error))
              }
        }
      }
    }
  }

  /** Read chunked message body (Transfer-Encoding: chunked) - streaming version
    *
    * RFC 9112 Section 7.1: Chunked transfer coding Format: chunk-size CRLF chunk-data CRLF ... 0
    * CRLF CRLF
    *
    * Returns Body.Stream to avoid buffering the entire body in memory. Enforces maxBodySize across
    * the sum of chunk sizes — a malicious client cannot bypass the size limit by splitting a large
    * payload across many chunks. A cumulative byte counter is shared across chunk pulls, which may
    * span fibers.
    */
  private def readChunkedBodyBuffered(reader: BufferedSocketReader, maxBodySize: Int): Eru[HttpError, Body] = {
    val bytesRead = new java.util.concurrent.atomic.AtomicLong(0)
    val chunkStream = createChunkStreamFromReader(reader, maxBodySize, bytesRead)
    Eru.succeed(Body.Stream(chunks = Eru.succeed(chunkStream), contentLength = None))
  }

  /** Creates a ChunkStream that lazily reads chunks from a BufferedSocketReader.
    *
    * This implements pull-based streaming - chunks are only read when pulled from the stream. This
    * avoids buffering the entire request body in memory.
    *
    * Contract:
    *   - `ChunkStream.pull` returns `Eru.succeed(Some((chunk, rest)))` for each next chunk,
    *     `Eru.succeed(None)` at the clean end of the framed body (after the terminating 0-sized
    *     chunk and its trailer section), and `Eru.fail(httpError)` on failure.
    *     `Body.Stream.toBytes` and `asString` and `ChunkStream.fold` and `toBytes` propagate that
    *     same typed failure unchanged.
    *   - Malformed chunk framing (invalid chunk size, bare-LF line ending, malformed or forbidden
    *     trailer, trailer flood) fails with `HttpError.InvalidRequest`; crossing the cumulative cap
    *     fails with `HttpError.PayloadTooLarge(total, max)` on the pull that would cross it; read
    *     timeouts fail with `HttpError.TimeoutError`; EOF while reading a chunk-size line, chunk
    *     payload, or trailer and socket/IO errors fail with `HttpError.NetworkError`. Earlier
    *     delivered chunks remain delivered.
    *   - Errors are observed only when pulled. A consumer that stops early or ignores the stream
    *     never sees a later framing, cap, or timeout failure and must discard the connection or
    *     message boundary instead of reusing it. On the server, an unconsumed or failed request
    *     body stream forces `Connection: close` and ends the keep-alive loop.
    *   - A failed pull terminates the stream. The failure is cached per stream step, so pulling the
    *     same stream value again returns the same `HttpError` without reading more bytes or
    *     producing a different error. The linear continuation `rest` is the contract after a
    *     successful pull; previously pulled chunk steps and repeated pulls after a successful chunk
    *     are not cached.
    */
  private def createChunkStreamFromReader(
    reader: BufferedSocketReader,
    maxBodySize: Int,
    bytesRead: java.util.concurrent.atomic.AtomicLong
  ): ChunkStream = {
    val terminalFailure = new java.util.concurrent.atomic.AtomicReference[Option[HttpError]](None)
    ChunkStream.eval {
      Eru.defer {
        terminalFailure.get() match {
          case Some(error) => Eru.succeed(ChunkStream.fail(error))
          case None =>
            readNextChunkFromReader(reader, maxBodySize, bytesRead).attempt.map {
              case Result.Success(Some(chunk)) =>
                ChunkStream.single(chunk) ++ createChunkStreamFromReader(reader, maxBodySize, bytesRead)

              case Result.Success(None) =>
                ChunkStream.Empty

              // Framing failures (malformed chunk size, forbidden trailer, cumulative-size cap) end
              // the stream in ChunkStream.Fail so consumers observe them. The failure is cached per
              // stream step: pulling this same stream value again returns the same HttpError
              // without touching the reader. A caller that never consumes the body never sees the
              // failure and must not reuse the connection; the server closes responses for
              // unconsumed request streams.
              case Result.Failure(e) =>
                terminalFailure.compareAndSet(None, Some(e)): Unit
                ChunkStream.fail(terminalFailure.get().getOrElse(e))
            }
        }
      }
    }
  }

  /** Read the next chunk from the reader.
    *
    * Returns None when the final 0-sized chunk is encountered (end of stream). Throws HttpError on
    * parse errors or I/O errors. Rejects chunks that would push cumulative body size over
    * maxBodySize.
    *
    * On the final 0-sized chunk the full trailer section is consumed up to its terminating empty
    * CRLF; consuming only a single line would desync keep-alive connections whenever any trailer
    * field line is present.
    */
  private def readNextChunkFromReader(
    reader: BufferedSocketReader,
    maxBodySize: Int,
    bytesRead: java.util.concurrent.atomic.AtomicLong
  ): Eru[HttpError, Option[Chunk]] = {
    for {
      chunkSizeLine <- readLineBuffered(reader)
      chunkSize <- parseChunkSize(chunkSizeLine)
      result <-
        if chunkSize == 0 then consumeChunkedTrailers(reader).map(_ => None)
        else if bytesRead.get() + chunkSize.toLong > maxBodySize.toLong then
          Eru.fail(HttpError.PayloadTooLarge(bytesRead.get() + chunkSize.toLong, maxBodySize))
        else
          for {
            bytes <- Eru.effect(reader.readBytes(chunkSize)).mapError {
              // The reader's socket-level deadline fired mid-chunk: typed so callers can
              // distinguish a timeout from a network failure.
              case e: java.net.SocketTimeoutException =>
                HttpError.TimeoutError(s"Request body timeout: ${e.getMessage}")
              case e: Exception =>
                HttpError.NetworkError(s"Error reading chunk: ${e.getMessage}", Some(e))
            }
            _ <- readLineBuffered(reader)
            _ = bytesRead.addAndGet(chunkSize.toLong): Unit
          } yield Some(Chunk.fromBytes(Bytes.fromArray(bytes)))
    } yield result
  }

  /** Consume the chunked trailer section per RFC 9112 §7.1.2.
    *
    * After the `0`-sized last-chunk line, the grammar is:
    * {{{
    *   trailer-section = *( field-line CRLF )
    *   CRLF   ; terminating blank line
    * }}}
    *
    * We read lines until an empty line is seen. Trailer field values are currently discarded
    * (eru-http does not yet surface trailers to handlers), but forbidden framing headers are
    * rejected outright per RFC 9112 §7.1.3 — a trailer-placed Content-Length / Transfer-Encoding /
    * Host is a classic smuggling vector if an upstream proxy disagrees about its effect.
    *
    * Bound: at most 64 non-empty trailer lines and at most the BufferedSocketReader's maxLineLength
    * per line. This keeps the trailer section O(1) even under a malicious trailer flood.
    */
  private def consumeChunkedTrailers(reader: BufferedSocketReader): Eru[HttpError, Unit] = {
    val MaxTrailerLines = 64

    def rejectFlood: Eru[HttpError, Unit] =
      Eru.fail(
        HttpError.InvalidRequest(
          InvalidRequest(s"Chunked trailer section exceeds $MaxTrailerLines fields", "RFC 9112 Section 7.1.2")
        )
      )

    def loop(remaining: Int): Eru[HttpError, Unit] =
      readLineBuffered(reader).flatMap {
        case "" => Eru.unit
        case _ if remaining <= 0 => rejectFlood
        case fieldLine => validateTrailerField(fieldLine).flatMap(_ => loop(remaining - 1))
      }

    loop(MaxTrailerLines)
  }

  /** Reject framing-critical fields in a chunked trailer (RFC 9112 §7.1.3). */
  private def validateTrailerField(line: String): Eru[HttpError, Unit] = {
    def fail(msg: String, rfc: String): Eru[HttpError, Unit] =
      Eru.fail(HttpError.InvalidRequest(InvalidRequest(msg, rfc)))

    line.indexOf(':') match {
      case idx if idx <= 0 =>
        fail(s"Malformed trailer line: $line", "RFC 9112 Section 7.1.2")
      case idx =>
        val name = line.substring(0, idx).trim.toLowerCase(java.util.Locale.ROOT)
        if ForbiddenTrailerFields.contains(name) then
          fail(s"Trailer field '$name' is forbidden in the trailer section", "RFC 9112 Section 7.1.3")
        else Eru.unit
    }
  }

  /** Header names that MUST NOT appear in a chunked trailer section. Lower-cased for the
    * case-insensitive lookup in `validateTrailerField`.
    */
  private val ForbiddenTrailerFields: Set[String] = Set(
    "content-length",
    "transfer-encoding",
    "host",
    "cache-control",
    "expect",
    "max-forwards",
    "pragma",
    "range",
    "te",
    "trailer",
    "www-authenticate",
    "authorization",
    "set-cookie",
    "cookie",
    "age",
    "expires",
    "date",
    "location",
    "retry-after",
    "vary",
    "warning",
    "content-encoding",
    "content-type",
    "content-range"
  )

  /** Parse chunk size from hex string (may include chunk extensions)
    */
  private def parseChunkSize(line: String): Eru[HttpError, Int] = {
    val sizeStr = line.split(";", 2)(0).trim
    if sizeStr.isEmpty || !sizeStr.forall(c =>
        (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
      )
    then {
      Eru.fail(
        HttpError.InvalidRequest(
          InvalidRequest(
            s"Invalid chunk size: $sizeStr",
            "RFC 9112 Section 7.1"
          )
        )
      )
    } else {
      Eru.effect {
        Integer.parseInt(sizeStr, 16)
      }.mapError { case _: NumberFormatException =>
        HttpError.InvalidRequest(
          InvalidRequest(
            s"Invalid chunk size: $sizeStr",
            "RFC 9112 Section 7.1"
          )
        )
      }
    }
  }
}

/** Public handle for parsing HTTP/1.1 responses from a `ReadableByteChannel` with an explicit body
  * cap, an optional request method, and a per-read timeout.
  *
  * The handle wraps the same `BufferedSocketReader` and parser internals as
  * `HttpParser.parseResponseWithReader`, so connection reuse keeps buffered bytes across responses.
  * The caller owns the channel; `ResponseReader` never closes it.
  *
  * Body cap: `parseResponse` and `parseResponseStreaming` bound the response body in bytes. A
  * `Content-Length` payload larger than `maxBodySize` fails with `HttpError.PayloadTooLarge` before
  * any body bytes are read or allocated. A `Transfer-Encoding: chunked` response is returned as
  * `Body.Stream`; the cumulative cap is checked on each `ChunkStream.pull`, and a chunk that
  * crosses it fails the pull with `HttpError.PayloadTooLarge`. `parseResponseStreaming` returns a
  * non-zero fixed `Content-Length` body within the cap as a live `Body.Stream` with
  * `contentLength = Some(declared)` and `mediaType = None`, without reading body bytes during
  * parse; `parseResponse` keeps returning `Body.Binary`. None of these streams is buffered as a
  * whole.
  *
  * Timeout: `readTimeoutMillis` is a per-read socket-level deadline in milliseconds; `0` disables
  * it. It applies to the status line, headers, a materialized fixed `Content-Length` body, and
  * every later `Body.Stream.pull` read (chunked chunk-size line, chunk payload, trailers, or a
  * fixed streaming pull). It stays set on the reader after parsing returns, and changing it between
  * pulls updates the live stream deadline. Expiry surfaces as `HttpError.TimeoutError`.
  *
  * Timeout enforcement is provided by `BufferedSocketReader` for `SocketChannel` and
  * `SSLSocketChannel`. For an arbitrary `ReadableByteChannel`, the timeout cannot interrupt a
  * blocking `read`.
  *
  * Connection state: the channel is not closed when a read times out, but a timed-out response has
  * consumed a partial message and is not at a message boundary. After a timeout the caller must
  * close or discard the connection and must not call `reset()` or reuse the reader. Call `reset()`
  * only between complete responses, after a materialized fixed body is fully read, a fixed
  * streaming body is consumed to clean `None`, or a chunked `Body.Stream` has been fully consumed
  * through its terminating chunk and trailers. `reset()` preserves unread bytes of the next
  * response, clears line state, and does not reset `readTimeoutMillis`. `hasBufferedData` exposes
  * the reader's buffered state for callers that need to reject stray bytes. Do not call `reset()`
  * after a timeout, an early stop, or an incomplete body.
  *
  * Stream contract: a `Body.Stream` is consumed linearly through `ChunkStream.pull`, which returns
  * `Some((chunk, rest))` per chunk, `None` at the clean end, and a typed `HttpError` on failure
  * (`PayloadTooLarge`, `TimeoutError`, `InvalidRequest`, or `NetworkError`). For a fixed streaming
  * body, `None` arrives only after exactly the declared length, truncation fails with
  * `NetworkError`, timeout fails with `TimeoutError`, and the stream never reads past the declared
  * length. A failed pull terminates the stream, and a parser-produced stream caches its terminal
  * failure per stream step so pulling the same failed stream value again returns the same error
  * without reading further bytes. Earlier delivered chunks remain delivered. Errors are observed
  * only when pulled: a caller that stops early or ignores the stream never sees a later failure and
  * must discard the connection instead of calling `reset()` or reusing the reader.
  *
  * Raw parser contract: `ResponseReader` parses HTTP/1.1 message framing only and does not call
  * `Response.validate`. Callers that need RFC 9110 validation must call `Response.validate`
  * explicitly.
  */
final class ResponseReader private[http] (private val reader: BufferedSocketReader) {

  /** Parses the next HTTP/1.1 response from this handle.
    *
    * Raw parser contract: this method parses HTTP/1.1 message framing only and does not call
    * `Response.validate`. Callers that need RFC 9110 validation must call `Response.validate`
    * explicitly.
    *
    * @param maxBodySize
    *   maximum body size in bytes; exactly `maxBodySize` is accepted and `maxBodySize + 1` fails
    *   with `HttpError.PayloadTooLarge`
    * @param requestMethod
    *   request method, used to treat HEAD responses as bodyless; 204 and 304 are always bodyless
    * @return
    *   an Eru effect containing the parsed response, or a typed `HttpError`
    */
  def parseResponse(
    maxBodySize: Int = Int.MaxValue,
    requestMethod: Option[Method] = None
  ): Eru[HttpError, Response[Body]] =
    HttpParser.parseResponseWithReader(reader, maxBodySize, requestMethod)

  /** Parses the next HTTP/1.1 response, returning a fixed `Content-Length` body as a live
    * `Body.Stream` instead of materializing it.
    *
    * Framing, cap, and bodyless rules match [[parseResponse]]. A non-zero declared length within
    * `maxBodySize` returns after headers with `Body.Stream` whose `contentLength` is
    * `Some(declared)` and `mediaType` is `None`, without reading the body during parse. Pulls read
    * bounded chunks of available bytes, return `None` only after exactly the declared bytes, cache
    * a terminal failure per stream step, and map timeout to `HttpError.TimeoutError` and premature
    * EOF or I/O failure to `HttpError.NetworkError`. Call `reset()` only after the fixed stream has
    * been consumed to clean `None` (or after a bodyless or zero-length response), never after an
    * early stop, failure, or timeout.
    *
    * Raw parser contract: this method parses HTTP/1.1 message framing only and does not call
    * `Response.validate`. Callers that need RFC 9110 validation must call `Response.validate`
    * explicitly.
    *
    * @param maxBodySize
    *   maximum body size in bytes; exactly `maxBodySize` is accepted and `maxBodySize + 1` fails
    *   with `HttpError.PayloadTooLarge` before any read
    * @param requestMethod
    *   request method, used to treat HEAD responses as bodyless; 204 and 304 are always bodyless
    * @return
    *   an Eru effect containing the parsed response, or a typed `HttpError`
    */
  def parseResponseStreaming(
    maxBodySize: Int = Int.MaxValue,
    requestMethod: Option[Method] = None
  ): Eru[HttpError, Response[Body]] =
    HttpParser.parseResponseWithReaderStreaming(reader, maxBodySize, requestMethod)

  /** Per-read socket-level timeout in milliseconds; `0` disables it. */
  def readTimeoutMillis: Int = reader.readTimeoutMillis

  /** Sets the per-read timeout; applies to reads performed after this call. */
  def readTimeoutMillis_=(millis: Int): Unit = reader.readTimeoutMillis = millis

  /** Resets reader state for the next complete response, preserving unread buffered bytes. */
  def reset(): Unit = reader.reset()

  /** Returns whether the reader holds unread buffered bytes. */
  def hasBufferedData: Boolean = reader.hasBufferedData
}

object ResponseReader {

  /** Creates a handle over `channel` using the existing `BufferedSocketReader` defaults. */
  def apply(
    channel: ReadableByteChannel,
    bufferSize: Int = 8192,
    maxLineLength: Int = 8192,
    seedBytes: Array[Byte] = Array.emptyByteArray
  ): ResponseReader =
    new ResponseReader(new BufferedSocketReader(channel, bufferSize, maxLineLength, seedBytes))
}
