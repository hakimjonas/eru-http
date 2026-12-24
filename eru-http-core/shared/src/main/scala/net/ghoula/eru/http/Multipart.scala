package net.ghoula.eru.http

import net.ghoula.eru.*

/** Multipart form data support per RFC 7578.
  *
  * Provides parsing and encoding of multipart/form-data content, commonly used for file uploads in
  * HTTP forms.
  *
  * Key features:
  *   - RFC 7578 compliant boundary generation and formatting
  *   - Support for form fields and file uploads
  *   - Proper CRLF line ending handling
  *   - Content-Disposition header parsing
  *   - Binary-safe encoding and decoding
  *
  * Example usage:
  * {{{
  * val parts = List(
  *   Part.formField("username", "john"),
  *   Part.fileFromBytes("avatar", "photo.jpg", MediaType.imageJpeg, imageBytes)
  * )
  * val multipart = Multipart.formData(parts).unsafeRunSync()
  * val body = multipart.toBody.unsafeRunSync()
  * }}}
  */

/** A single part in a multipart message.
  *
  * Each part has a name (from Content-Disposition), optional headers, an optional filename (for
  * file uploads), and a body containing the part's data.
  *
  * @param name
  *   the name of this part from Content-Disposition
  * @param headers
  *   additional headers for this part (excludes Content-Disposition which is generated)
  * @param filename
  *   optional filename for file uploads
  * @param body
  *   the content of this part
  */
final case class Part(
  name: String,
  headers: Headers = Headers.empty,
  filename: Option[String] = None,
  body: Body
) {

  /** Returns the Content-Type for this part, if any.
    *
    * @return
    *   the media type of this part's body, or None if not specified
    */
  def contentType: Option[MediaType] = body.mediaType

  /** Generates the Content-Disposition header value for this part.
    *
    * Format: form-data; name="fieldname"[; filename="filename.txt"]
    *
    * @return
    *   the Content-Disposition header value for this part
    */
  private[http] def contentDispositionValue: String = {
    val nameParam = s"""name="${Part.escapeQuotedString(name)}""""
    filename match {
      case Some(fn) =>
        val filenameParam = s"""filename="${Part.escapeQuotedString(fn)}""""
        s"form-data; $nameParam; $filenameParam"
      case None =>
        s"form-data; $nameParam"
    }
  }
}

object Part {

  /** Creates a form field part (simple text field).
    *
    * @param name
    *   the field name
    * @param value
    *   the field value
    * @return
    *   a Part representing a text form field
    */
  def formField(name: String, value: String): Part = {
    Part(
      name = name,
      headers = Headers.empty,
      filename = None,
      body = Body.text(value, MediaType.textPlain.withCharset("utf-8"))
    )
  }

  /** Creates a file upload part from a Body.
    *
    * @param name
    *   the field name
    * @param filename
    *   the filename to report
    * @param contentType
    *   the media type of the file
    * @param body
    *   the file content
    * @return
    *   an Eru effect producing a Part representing a file upload
    */
  def file(name: String, filename: String, contentType: MediaType, body: Body): Eru[HttpError, Part] = {
    Eru.succeed(
      Part(
        name = name,
        headers = Headers.empty,
        filename = Some(filename),
        body = body match {
          case Body.Empty => Body.Binary(Bytes.empty, Some(contentType))
          case Body.Text(value, _, charset) =>
            Body.Binary(Bytes.fromString(value, charset), Some(contentType))
          case Body.Binary(value, _) => Body.Binary(value, Some(contentType))
          case stream: Body.Stream => stream.copy(mediaType = Some(contentType))
        }
      )
    )
  }

  /** Creates a file upload part from bytes.
    *
    * @param name
    *   the field name
    * @param filename
    *   the filename to report
    * @param contentType
    *   the media type of the file
    * @param bytes
    *   the file content as bytes
    * @return
    *   an Eru effect producing a Part representing a file upload
    */
  def fileFromBytes(
    name: String,
    filename: String,
    contentType: MediaType,
    bytes: Bytes
  ): Eru[HttpError, Part] = {
    Eru.succeed(
      Part(
        name = name,
        headers = Headers.empty,
        filename = Some(filename),
        body = Body.Binary(bytes, Some(contentType))
      )
    )
  }

  /** Escapes a string for use in a quoted-string per RFC 9110.
    *
    * Escapes backslash and double-quote characters.
    *
    * @param value
    *   the string to escape
    * @return
    *   the escaped string safe for use in quoted-string contexts
    */
  private def escapeQuotedString(value: String): String = {
    val result = new StringBuilder
    value.foreach {
      case '"' => result.append("\\\"")
      case '\\' => result.append("\\\\")
      case c => result.append(c)
    }
    result.toString
  }

  /** Parses Content-Disposition header to extract name and filename parameters.
    *
    * Format: form-data; name="fieldname"[; filename="filename.txt"]
    *
    * @param headerValue
    *   the Content-Disposition header value
    * @return
    *   (name, optionalFilename) or error
    */
  private[http] def parseContentDisposition(
    headerValue: String
  ): Eru[HttpError, (String, Option[String])] = {
    val parts = splitParameters(headerValue)

    if parts.isEmpty then {
      Eru.fail(HttpError.ProtocolError("Empty Content-Disposition header", "RFC 7578"))
    } else {
      val disposition = parts.head.trim.toLowerCase(java.util.Locale.ROOT)
      if disposition != "form-data" then {
        Eru.fail(
          HttpError.ProtocolError(
            s"Content-Disposition must be 'form-data', got '$disposition'",
            "RFC 7578"
          )
        )
      } else {
        final case class Params(name: Option[String] = None, filename: Option[String] = None)

        val params = parts.tail.foldLeft(Params()) { (acc, param) =>
          parseParameter(param.trim) match {
            case ("name", value) => acc.copy(name = Some(value))
            case ("filename", value) => acc.copy(filename = Some(value))
            case _ => acc
          }
        }

        params.name match {
          case Some(n) => Eru.succeed((n, params.filename))
          case None =>
            Eru.fail(
              HttpError.ProtocolError("Content-Disposition must have 'name' parameter", "RFC 7578")
            )
        }
      }
    }
  }

  /** Splits a header value on semicolons, respecting quoted strings.
    *
    * @param s
    *   the string to split
    * @return
    *   the list of parameter strings
    */
  private def splitParameters(s: String): List[String] = {
    enum State {
      case Normal
      case InQuotes
      case Escaped
    }

    @scala.annotation.tailrec
    def loop(pos: Int, state: State, current: StringBuilder, parts: List[String]): List[String] = {
      if pos >= s.length then {
        if current.nonEmpty then current.toString :: parts else parts
      } else {
        val c = s.charAt(pos)
        state match {
          case State.Escaped =>
            current.append(c)
            loop(pos + 1, State.InQuotes, current, parts)

          case State.InQuotes =>
            c match {
              case '\\' =>
                current.append(c)
                loop(pos + 1, State.Escaped, current, parts)
              case '"' =>
                current.append(c)
                loop(pos + 1, State.Normal, current, parts)
              case _ =>
                current.append(c)
                loop(pos + 1, State.InQuotes, current, parts)
            }

          case State.Normal =>
            c match {
              case '"' =>
                current.append(c)
                loop(pos + 1, State.InQuotes, current, parts)
              case ';' =>
                val newParts = current.toString :: parts
                current.setLength(0)
                loop(pos + 1, State.Normal, current, newParts)
              case _ =>
                current.append(c)
                loop(pos + 1, State.Normal, current, parts)
            }
        }
      }
    }

    loop(0, State.Normal, new StringBuilder, Nil).reverse
  }

  /** Parses a single parameter like name="value" or name=value.
    *
    * Returns (key, value) with quotes removed from value.
    *
    * @param param
    *   the parameter string to parse
    * @return
    *   a tuple of (key, value) with quotes removed from value
    */
  private def parseParameter(param: String): (String, String) = {
    param.split("=", 2) match {
      case Array(key, value) =>
        val trimmedKey = key.trim
        val trimmedValue = value.trim
        val unquotedValue = if trimmedValue.startsWith("\"") && trimmedValue.endsWith("\"") then {
          unescapeQuotedString(trimmedValue.substring(1, trimmedValue.length - 1))
        } else {
          trimmedValue
        }
        (trimmedKey.toLowerCase(java.util.Locale.ROOT), unquotedValue)
      case _ => ("", "")
    }
  }

  /** Unescapes a quoted-string per RFC 9110.
    *
    * @param s
    *   the escaped string
    * @return
    *   the unescaped string
    */
  private def unescapeQuotedString(s: String): String = {
    @scala.annotation.tailrec
    def loop(pos: Int, escaped: Boolean, result: StringBuilder): String = {
      if pos >= s.length then {
        result.toString
      } else {
        val c = s.charAt(pos)
        if escaped then {
          result.append(c)
          loop(pos + 1, false, result)
        } else if c == '\\' then {
          loop(pos + 1, true, result)
        } else {
          result.append(c)
          loop(pos + 1, false, result)
        }
      }
    }

    loop(0, false, new StringBuilder)
  }
}

/** Multipart form data per RFC 7578.
  *
  * A collection of parts separated by a boundary string. Each part can be a form field or a file
  * upload.
  *
  * @param parts
  *   the list of parts in this multipart message
  * @param boundary
  *   the boundary string separating parts
  */
final case class Multipart(
  parts: List[Part],
  boundary: String
) {

  /** Converts this multipart message to a Body.
    *
    * Encodes all parts using the multipart/form-data format with CRLF line endings. Streaming parts
    * are not supported and produce a typed EncodeError; other body shapes are pure conversions.
    * Part bodies are encoded as ISO-8859-1 so arbitrary bytes round-trip through String without
    * corruption.
    *
    * @return
    *   an Eru effect producing the encoded Body
    */
  def toBody: Eru[HttpError, Body] = {
    if parts.isEmpty then {
      Eru.fail(HttpError.ProtocolError("Multipart must have at least one part", "RFC 7578"))
    } else {
      val partBytesEru: Eru[HttpError, List[Bytes]] = Eru.foreach(parts) { part =>
        part.body match {
          case Body.Empty => Eru.succeed(Bytes.empty)
          case Body.Text(value, _, charset) => Eru.succeed(Bytes.fromString(value, charset))
          case Body.Binary(bytes, _) => Eru.succeed(bytes)
          case _: Body.Stream =>
            Eru.fail(
              HttpError.BodyEncodeError(EncodeError("Streaming parts not yet supported in multipart encoding"))
            )
        }
      }

      partBytesEru.map { partBytesList =>
        val builder = new StringBuilder

        parts.zip(partBytesList).foreach { case (part, bodyBytes) =>
          builder.append("--").append(boundary).append("\r\n")
          builder.append("Content-Disposition: ").append(part.contentDispositionValue).append("\r\n")
          part.contentType.foreach { ct =>
            builder.append("Content-Type: ").append(ct.value).append("\r\n")
          }
          builder.append("\r\n")
          builder.append(bodyBytes.asString(Charset.ISO_8859_1)).append("\r\n")
        }

        builder.append("--").append(boundary).append("--").append("\r\n")

        val fullBytes = Bytes.fromString(builder.toString, Charset.ISO_8859_1)
        Body.Binary(fullBytes, Some(contentType))
      }
    }
  }

  /** Returns the Content-Type for this multipart message.
    *
    * Format: multipart/form-data; boundary={boundary}
    *
    * @return
    *   the media type with boundary parameter
    */
  def contentType: MediaType = {
    MediaType.multipartFormData.withParameter("boundary", boundary)
  }
}

object Multipart {

  /** Creates a multipart/form-data message from parts.
    *
    * Generates a random boundary string automatically.
    *
    * @param parts
    *   the parts to include
    * @return
    *   an Eru effect producing the Multipart, or a ProtocolError when parts is empty
    */
  def formData(parts: List[Part]): Eru[HttpError, Multipart] = {
    if parts.isEmpty then {
      Eru.fail(HttpError.ProtocolError("Multipart must have at least one part", "RFC 7578"))
    } else {
      Eru.succeed(Multipart(parts, generateBoundary))
    }
  }

  /** Parses a multipart/form-data body.
    *
    * @param body
    *   the body to parse
    * @param boundary
    *   the boundary string from Content-Type header
    * @return
    *   an Eru effect producing the parsed Multipart, or an error when the boundary is empty or the
    *   body cannot be read
    */
  def parse(body: Body, boundary: String): Eru[HttpError, Multipart] = {
    if boundary.isEmpty then {
      Eru.fail(HttpError.ProtocolError("Boundary cannot be empty", "RFC 7578"))
    } else {
      val bytesEru: Eru[HttpError, Bytes] = body match {
        case Body.Empty => Eru.succeed(Bytes.empty)
        case Body.Text(value, _, charset) => Eru.succeed(Bytes.fromString(value, charset))
        case Body.Binary(bytes, _) => Eru.succeed(bytes)
        case stream: Body.Stream =>
          stream.toBytes.mapError { _ =>
            HttpError.BodyDecodeError(DecodeError("Failed to read stream for multipart parsing"))
          }
      }

      bytesEru.flatMap { bytes =>
        parseBytes(bytes, boundary)
      }
    }
  }

  private final case class RawPart(headerLines: List[String], bodyBytes: Bytes)

  private final case class PartFields(
    name: Option[String] = None,
    filename: Option[String] = None,
    contentType: Option[MediaType] = None,
    headers: List[(String, String)] = Nil
  )

  private def wrapMultipartBodyError(error: HttpError): HttpError = {
    val cause = EruException(error)
    HttpError.BodyDecodeError(
      DecodeError(s"Failed to parse multipart body: ${cause.getMessage}", Some(cause))
    )
  }

  private def parsePartFields(rawPart: RawPart): Eru[HttpError, PartFields] =
    rawPart.headerLines.foldLeft(Eru.succeed(PartFields())) { (accEru, line) =>
      accEru.flatMap { acc =>
        val colonIndex = line.indexOf(':')
        if colonIndex > 0 then {
          val headerName = line.substring(0, colonIndex).trim
          val headerValue = line.substring(colonIndex + 1).trim

          headerName.toLowerCase(java.util.Locale.ROOT) match {
            case "content-disposition" =>
              Part
                .parseContentDisposition(headerValue)
                .map { case (n, fn) => acc.copy(name = Some(n), filename = fn) }
                .mapError(wrapMultipartBodyError)
            case "content-type" =>
              MediaType.parse(headerValue).attempt.map {
                case Result.Success(mt) => acc.copy(contentType = Some(mt))
                case Result.Failure(_) => acc
              }
            case _ =>
              Eru.succeed(acc.copy(headers = acc.headers :+ (headerName -> headerValue)))
          }
        } else Eru.succeed(acc)
      }
    }

  private def buildPartHeaders(entries: List[(String, String)]): Eru[HttpError, Headers] =
    entries.foldLeft(Eru.succeed(Headers.empty): Eru[HttpError, Headers]) { (headersEru, entry) =>
      val (name, value) = entry
      headersEru.flatMap { headers =>
        headers.add(name, value).attempt.map {
          case Result.Success(updated) => updated
          case Result.Failure(_) => headers
        }
      }
    }

  private def buildPart(fields: PartFields, bodyBytes: Bytes): Eru[HttpError, Option[Part]] =
    buildPartHeaders(fields.headers).map { headers =>
      fields.name.map { name =>
        val partBody = fields.contentType match {
          case Some(ct) => Body.Binary(bodyBytes, Some(ct))
          case None => Body.Binary(bodyBytes, Some(MediaType.applicationOctetStream))
        }
        Part(name, headers, fields.filename, partBody)
      }
    }

  /** Parses multipart bytes with a given boundary.
    *
    * Content is decoded as ISO-8859-1 to preserve arbitrary binary data. Raw parts are matched
    * without trimming so the original structure is kept intact.
    *
    * @param bytes
    *   the bytes to parse
    * @param boundary
    *   the boundary string
    * @return
    *   the parsed Multipart or an error
    */
  private def parseBytes(bytes: Bytes, boundary: String): Eru[HttpError, Multipart] = {
    val boundaryMarker = s"--$boundary"
    val finalBoundaryMarker = s"--$boundary--"

    val rawPartsEru: Eru[HttpError, List[RawPart]] =
      Eru.effect {
        val content = bytes.asString(Charset.ISO_8859_1)
        content.split(s"(?=--$boundary)").toList.flatMap { rawPart =>
          if rawPart.startsWith(boundaryMarker) && !rawPart.startsWith(finalBoundaryMarker) then {
            val withoutBoundary = rawPart.substring(boundaryMarker.length).stripPrefix("\r\n").stripPrefix("\n")

            val headerBodySplit = withoutBoundary.indexOf("\r\n\r\n") match {
              case -1 => withoutBoundary.indexOf("\n\n")
              case i => i
            }

            if headerBodySplit >= 0 then {
              val headerSection = withoutBoundary.substring(0, headerBodySplit)
              val separatorLen = if withoutBoundary.substring(headerBodySplit).startsWith("\r\n\r\n") then 4 else 2
              val bodySection = withoutBoundary.substring(headerBodySplit + separatorLen)
              val headerLines = headerSection.split("\r?\n").toList

              val cleanBodySection =
                if bodySection.endsWith("\r\n") then bodySection.substring(0, bodySection.length - 2)
                else if bodySection.endsWith("\n") then bodySection.substring(0, bodySection.length - 1)
                else bodySection

              val bodyBytes = Bytes.fromString(cleanBodySection, Charset.ISO_8859_1)
              Some(RawPart(headerLines, bodyBytes))
            } else None
          } else None
        }
      }.mapError { e =>
        HttpError.BodyDecodeError(
          DecodeError(s"Failed to parse multipart body: ${e.getMessage}", Some(e))
        )
      }

    rawPartsEru.flatMap { rawParts =>
      Eru
        .foreach(rawParts) { rawPart =>
          parsePartFields(rawPart).flatMap(fields => buildPart(fields, rawPart.bodyBytes))
        }
        .flatMap { parsedParts =>
          val partList = parsedParts.flatten
          if partList.isEmpty then
            Eru.fail(HttpError.BodyDecodeError(DecodeError("No valid parts found in multipart body")))
          else Eru.succeed(Multipart(partList, boundary))
        }
    }
  }

  /** Generates a random boundary string per RFC 7578.
    *
    * The boundary must not appear in any part content. The generated boundary is a prefixed 128-bit
    * SecureRandom hex string, which makes collisions with part content extremely unlikely.
    *
    * @return
    *   a boundary string safe for use in multipart messages
    */
  def generateBoundary: String = {
    val random = new java.security.SecureRandom()
    val bytes = new Array[Byte](16)
    random.nextBytes(bytes)
    s"----EruHttpFormBoundary${bytes.map("%02x".format(_)).mkString}"
  }
}

/** BodyEncoder for Multipart messages.
  *
  * Encodes a Multipart into a Body with appropriate Content-Type header. This encoder automatically
  * includes the boundary parameter in the Content-Type.
  */
given multipartEncoder: BodyEncoder[Multipart] = new BodyEncoder[Multipart] {
  def encode(mp: Multipart, mediaType: Option[MediaType]): Eru[EncodeError, Body] =
    mp.toBody.mapError(e => EncodeError(e.message))

  def defaultMediaType: MediaType = MediaType.multipartFormData
}

/** Creates a BodyDecoder for Multipart messages.
  *
  * The decoder requires a boundary parameter extracted from the Content-Type header. Extract the
  * boundary from the Content-Type header's parameters before creating the decoder.
  *
  * @param boundary
  *   the boundary string from the Content-Type header
  * @return
  *   a BodyDecoder that can parse multipart/form-data with the given boundary
  */
def multipartDecoder(boundary: String): BodyDecoder[Multipart] = new BodyDecoder[Multipart] {
  def decode(body: Body): Eru[DecodeError, Multipart] =
    Multipart.parse(body, boundary).mapError(e => DecodeError(e.message))

  def supportedMediaTypes: List[MediaType] = List(MediaType.multipartFormData)
}
