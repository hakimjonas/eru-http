package net.ghoula.eru.http.server

import net.ghoula.eru.http.*

/** Shared `HttpError`-to-response mapping.
  *
  * This table is the canonical server mapping: `NativeHttpServer.errorToResponse` and
  * `Middleware.errorHandlerDefault` both call [[toResponse]].
  */
private[server] object ErrorResponses {

  def toResponse(error: HttpError): Response[Body] = {
    val (status, message) = error match {
      case HttpError.InvalidMethod(_) =>
        (StatusCode.BadRequest, "Bad Request: Invalid HTTP method")
      case HttpError.InvalidUri(_) =>
        (StatusCode.BadRequest, "Bad Request: Invalid URI")
      case HttpError.InvalidRequest(_) =>
        (StatusCode.BadRequest, "Bad Request")
      case HttpError.InvalidResponse(_) =>
        (StatusCode.InternalServerError, "Internal Server Error")
      case HttpError.TimeoutError(_) =>
        (StatusCode.RequestTimeout, "Request Timeout")
      case e: HttpError.PayloadTooLarge =>
        (StatusCode.ContentTooLarge, e.message)
      case HttpError.BodyDecodeError(e) =>
        // A request body that cannot be decoded (including a chunked body that failed framing
        // mid-stream) is the client's error, not a server fault: answer 400, carrying a bounded
        // version of the decode message.
        (StatusCode.BadRequest, s"Bad Request: ${e.message.take(200)}")
      case _ =>
        (StatusCode.InternalServerError, "Internal Server Error")
    }

    val body = Body.Text(message, None, Charset.UTF8)
    val contentLength = message.getBytes(java.nio.charset.StandardCharsets.UTF_8).length.toString
    val headers = Headers.unsafeApply(
      HeaderNames.ContentType -> "text/plain; charset=utf-8",
      HeaderNames.ContentLength -> contentLength
    )
    Response(status = status, headers = headers, body = body)
  }
}
