package net.ghoula.eru.http

import com.aayushatharva.brotli4j.Brotli4jLoader
import com.aayushatharva.brotli4j.decoder.{BrotliInputStream, DecoderJNI}
import com.aayushatharva.brotli4j.encoder.{BrotliOutputStream, Encoder}

import java.io.*
import java.util.zip.*
import scala.util.control.NonFatal

import net.ghoula.eru.*

/** JVM implementation of compression and decompression for HTTP content encodings.
  *
  * Supports gzip, deflate, and brotli compression. Brotli support uses brotli4j library which
  * includes native libraries for major platforms (Linux, macOS, Windows).
  */
object Compression {

  /** Default decompression output limit: 64 MiB.
    *
    * The two-argument decompression helpers use this value. Callers that trust a larger body pass
    * an explicit limit, including [[Long.MaxValue]] when they mean unbounded.
    */
  val DefaultMaxBytes: Long = 64L * 1024 * 1024

  /** Pull-driven incremental decompressor over a [[ChunkStream]].
    *
    * Each `pull` returns at most one non-empty chunk of at most 8192 bytes for gzip, deflate, and
    * brotli, or `None` exactly once at clean completion. After `None`, later pulls return `None`
    * without pulling the source. A codec or source failure terminates the decompressor; later pulls
    * fail with the same [[CompressionError]] without pulling the source. Call `close()` when
    * stopping before completion to release codec resources; `close()` is idempotent.
    */
  sealed trait ChunkDecompressor extends AutoCloseable {

    /** Pulls the next decompressed chunk, or `None` when the stream completes. */
    def pull: Eru[CompressionError, Option[Chunk]]

    /** Releases codec resources. Idempotent. */
    def close(): Unit
  }

  /** Pull-driven incremental compressor over a [[ChunkStream]].
    *
    * Each `pull` returns one non-empty compressed chunk of at most 8192 bytes, or `None` exactly
    * once after the compressed stream is finished. After `None`, later pulls return `None` without
    * pulling the source. A codec or source failure terminates the compressor; later pulls fail with
    * the same [[CompressionError]] without pulling the source. Call `close()` when stopping before
    * completion to release codec resources; `close()` is idempotent.
    */
  sealed trait ChunkCompressor extends AutoCloseable {

    /** Pulls the next compressed chunk, or `None` when the compressed stream completes. */
    def pull: Eru[CompressionError, Option[Chunk]]

    /** Releases codec resources. Idempotent. */
    def close(): Unit
  }

  private val StreamChunkSize: Int = 8192
  private val CompressInputSliceSize: Int = 8192

  private def streamingCodecError(
    encoding: String,
    operation: String,
    detail: String
  ): CompressionError =
    CompressionError(s"$encoding $operation failed: $detail", None, None)

  private def streamingExceptionError(
    encoding: String,
    operation: String,
    error: Throwable
  ): CompressionError = {
    val detail = Option(error.getMessage).filter(_.nonEmpty).getOrElse(error.getClass.getSimpleName)
    CompressionError(
      s"$encoding $operation failed: $detail",
      Some(error.getClass.getSimpleName),
      Some(error)
    )
  }

  private def streamingSourceError(
    encoding: String,
    operation: String,
    error: HttpError
  ): CompressionError =
    CompressionError(
      s"$encoding $operation failed: source stream failed: ${error.message}",
      Some(error.getClass.getSimpleName),
      Some(error.toException)
    )

  private def streamingLimitError(encoding: String, limit: Long): CompressionError =
    CompressionError(
      s"$encoding output exceeds the $limit-byte limit",
      Some("Pass a larger maxBytes value only for bodies you trust."),
      None
    )

  private def closedCodecError(encoding: String, role: String): CompressionError =
    CompressionError(s"$encoding $role is closed", None, None)

  private def unsupportedStreamingEncoding(encoding: ContentEncoding): CompressionError =
    CompressionError(s"Unsupported compression/decompression encoding: ${encoding.value}", None, None)

  private def brotliUnavailable(operation: String): CompressionError =
    CompressionError(
      s"Brotli $operation not available on this platform",
      Some("Native library failed to load")
    )

  private def negativeLimitError(maxBytes: Long): CompressionError =
    CompressionError(s"maxBytes must be non-negative, got $maxBytes", None, None)

  /** Raised inside a decode loop when the output would cross the caller's limit. */
  private final class OutputLimitExceeded(val encoding: String, val limit: Long)
      extends RuntimeException(s"$encoding output exceeds the $limit-byte limit")

  private def decompressionError(encoding: String)(error: Throwable): CompressionError =
    error match {
      case limit: OutputLimitExceeded =>
        CompressionError(
          limit.getMessage,
          Some("Pass a larger maxBytes value only for bodies you trust."),
          None
        )
      case other =>
        CompressionError(
          s"$encoding decompression failed: ${other.getMessage}",
          Some(other.getClass.getSimpleName),
          Some(other)
        )
    }

  /** Copy an input stream to Bytes, failing before a chunk crosses `maxBytes`. */
  private def readBounded(in: InputStream, maxBytes: Long, encoding: String): Bytes = {
    val out = new ByteArrayOutputStream()
    val buffer = new Array[Byte](8192)
    var total = 0L
    var len = in.read(buffer)
    while len > 0 do {
      total += len
      if total > maxBytes then throw new OutputLimitExceeded(encoding, maxBytes)
      out.write(buffer, 0, len)
      len = in.read(buffer)
    }
    Bytes.fromArray(out.toByteArray)
  }

  private lazy val brotliAvailable: Boolean =
    probeExecSupport
      .flatMap(_ => probeBrotli)
      .fold(
        msg => { System.err.println(s"Warning: $msg"); false },
        _ => true
      )

  private def probeExecSupport: Either[String, Unit] = {
    val dir = Option(System.getProperty("eru.native.workdir"))
      .orElse(Option(System.getProperty("java.io.tmpdir")))
      .map(java.nio.file.Path.of(_))
      .toRight("No tmpdir available")
    dir.flatMap { path =>
      val probe = java.nio.file.Files.createTempFile(path, "eru-", ".probe")
      val executable = probe.toFile.nn.setExecutable(true) && probe.toFile.nn.canExecute()
      java.nio.file.Files.deleteIfExists(probe)
      Either.cond(
        executable,
        (),
        s"Brotli not available (${path} is noexec). Set -Deru.native.workdir to an executable directory."
      )
    }
  }

  private def probeBrotli: Either[String, Unit] =
    scala.util
      .Try(Brotli4jLoader.ensureAvailability())
      .toEither
      .left
      .map(e => s"Brotli native library failed to load: ${e.getMessage}")

  /** Whether a codec for this encoding is available on this platform.
    *
    * Gzip, deflate, and identity are always available via java.util.zip; brotli requires the
    * brotli4j native library, so availability is probed once at load time.
    */
  def isSupported(encoding: ContentEncoding): Boolean = encoding match {
    case ContentEncoding.Gzip | ContentEncoding.Deflate | ContentEncoding.Identity => true
    case ContentEncoding.Brotli => brotliAvailable
    case _ => false
  }

  /** Compresses bytes using the specified encoding.
    *
    * @param bytes
    *   the uncompressed data
    * @param encoding
    *   the compression encoding to use
    * @return
    *   compressed bytes or an error
    */
  def compress(bytes: Bytes, encoding: ContentEncoding): Eru[CompressionError, Bytes] = {
    encoding match {
      case ContentEncoding.Gzip => compressGzip(bytes)
      case ContentEncoding.Deflate => compressDeflate(bytes)
      case ContentEncoding.Identity => Eru.succeed(bytes)
      case ContentEncoding.Brotli => compressBrotli(bytes)
      case other =>
        Eru.fail(CompressionError(s"Unsupported compression encoding: ${other.value}", None))
    }
  }

  /** Decompresses bytes using the specified encoding, with a 64 MiB output limit.
    *
    * This overload delegates to [[decompress(bytes, encoding, maxBytes)]] with [[DefaultMaxBytes]].
    * Pass a larger limit explicitly, including [[Long.MaxValue]], for bodies you trust.
    *
    * @param bytes
    *   the compressed data
    * @param encoding
    *   the compression encoding used
    * @return
    *   decompressed bytes or an error
    */
  def decompress(bytes: Bytes, encoding: ContentEncoding): Eru[CompressionError, Bytes] =
    decompress(bytes, encoding, DefaultMaxBytes)

  /** Decompresses bytes using the specified encoding and output limit.
    *
    * The limit is checked while decoding, before a chunk is appended. A body that would exceed it
    * fails with a CompressionError naming the encoding and the limit. Identity is not decoded and
    * is returned unchanged.
    *
    * @param bytes
    *   the compressed data
    * @param encoding
    *   the compression encoding used
    * @param maxBytes
    *   maximum decompressed size; [[Long.MaxValue]] means unbounded
    * @return
    *   decompressed bytes or an error
    */
  def decompress(bytes: Bytes, encoding: ContentEncoding, maxBytes: Long): Eru[CompressionError, Bytes] = {
    encoding match {
      case ContentEncoding.Gzip => decompressGzip(bytes, maxBytes)
      case ContentEncoding.Deflate => decompressDeflate(bytes, maxBytes)
      case ContentEncoding.Identity => Eru.succeed(bytes)
      case ContentEncoding.Brotli => decompressBrotli(bytes, maxBytes)
      case other =>
        Eru.fail(CompressionError(s"Unsupported decompression encoding: ${other.value}", None))
    }
  }

  /** Compresses a chunk stream using the specified encoding.
    *
    * This is a materializing compatibility API: the stream is collected with `toBytes` and
    * compressed as a whole. For incremental, pull-driven compression that consumes chunks as it
    * encodes, use [[compressChunks]].
    *
    * @param stream
    *   the uncompressed chunk stream
    * @param encoding
    *   the compression encoding to use
    * @return
    *   compressed chunk stream or an error
    */
  def compressStream(
    stream: ChunkStream,
    encoding: ContentEncoding
  ): Eru[CompressionError, ChunkStream] = {
    encoding match {
      case ContentEncoding.Identity => Eru.succeed(stream)
      case _ =>
        // A failure in the source stream (framing error, decompression failure) is carried into
        // the compressed stream as ChunkStream.Fail so the response write observes it instead of
        // silently compressing a truncated body.
        stream.toBytes.attempt.flatMap {
          case Result.Success(bytes) =>
            compress(bytes, encoding).map(compressed => ChunkStream.fromBytes(compressed))
          case Result.Failure(e) =>
            Eru.succeed(ChunkStream.fail(e)) // HttpError only: toBytes cannot fail with CompressionError
        }
    }
  }

  /** Decompresses a chunk stream using the specified encoding, with a 64 MiB output limit.
    *
    * This is a materializing compatibility API: the stream is collected with `toBytes` and
    * decompressed as a whole. For incremental, pull-driven decompression with a bounded per-pull
    * chunk and a cumulative output cap, use [[decompressChunks]]. The input collection is bounded
    * by the stream's own framing limit; the output limit is enforced during decoding. This overload
    * delegates to [[decompressStream(stream, encoding, maxBytes)]] with [[DefaultMaxBytes]].
    *
    * @param stream
    *   the compressed chunk stream
    * @param encoding
    *   the compression encoding used
    * @return
    *   decompressed chunk stream or an error
    */
  def decompressStream(
    stream: ChunkStream,
    encoding: ContentEncoding
  ): Eru[CompressionError, ChunkStream] =
    decompressStream(stream, encoding, DefaultMaxBytes)

  /** Decompresses a chunk stream using the specified encoding and output limit.
    *
    * This is a materializing compatibility API: the stream is collected and decompressed as a
    * whole. The limit is checked while decoding, so the decompressed bytes never exceed it. For
    * incremental, pull-driven decompression use [[decompressChunks]].
    *
    * @param stream
    *   the compressed chunk stream
    * @param encoding
    *   the compression encoding used
    * @param maxBytes
    *   maximum decompressed size; [[Long.MaxValue]] means unbounded
    * @return
    *   decompressed chunk stream or an error
    */
  def decompressStream(
    stream: ChunkStream,
    encoding: ContentEncoding,
    maxBytes: Long
  ): Eru[CompressionError, ChunkStream] = {
    encoding match {
      case ContentEncoding.Identity => Eru.succeed(stream)
      case _ =>
        // See compressStream: source failures ride into the output stream as ChunkStream.Fail.
        stream.toBytes.attempt.flatMap {
          case Result.Success(bytes) =>
            decompress(bytes, encoding, maxBytes).map(decompressed => ChunkStream.fromBytes(decompressed))
          case Result.Failure(e) =>
            Eru.succeed(ChunkStream.fail(e)) // HttpError only: toBytes cannot fail with CompressionError
        }
    }
  }

  /** Opens an incremental pull-driven decompressor over a chunk stream, with a 64 MiB output cap.
    *
    * This overload delegates to [[decompressChunks(stream, encoding, maxBytes)]] with
    * [[DefaultMaxBytes]].
    *
    * @param stream
    *   the compressed chunk stream
    * @param encoding
    *   the compression encoding to use
    * @return
    *   an incremental decompressor or a construction error
    */
  def decompressChunks(
    stream: ChunkStream,
    encoding: ContentEncoding
  ): Eru[CompressionError, ChunkDecompressor] =
    decompressChunks(stream, encoding, DefaultMaxBytes)

  /** Opens an incremental pull-driven decompressor over a chunk stream with a cumulative cap.
    *
    * Supports `Gzip`, `Deflate`, `Brotli`, and `Identity`. `Compress` and custom encodings fail in
    * the returned constructor effect before any source pull; brotli when unavailable fails there
    * too. A negative `maxBytes` fails in the constructor effect before any source pull; `0` is
    * valid and accepts an encoding whose decompressed output is empty.
    *
    * For gzip, deflate, and brotli, each `pull` returns a non-empty chunk of at most 8192 bytes or
    * `None` at clean completion, and total delivered bytes never exceed `maxBytes`. A pull that
    * would produce bytes beyond the cap fails with the existing cap [[CompressionError]] and does
    * not deliver bytes beyond the cap; earlier chunks remain delivered. Output size equal to
    * `maxBytes` is delivered in full and followed by `None`. Gzip decodes concatenated members in
    * order and verifies each member's CRC32 and ISIZE. For gzip, deflate, and brotli, bytes after
    * the final valid stream fail with a [[CompressionError]] naming the encoding; this is stricter
    * than the whole-body [[decompress]] helpers, whose trailing-byte behavior is unchanged.
    * Truncated or corrupt input fails naming the encoding instead of returning `None`. Empty
    * compressed input fails for gzip, deflate, and brotli.
    *
    * `Identity` is a pass-through over the source stream: chunks are returned unchanged, including
    * empty source chunks, and a non-negative `maxBytes` is ignored, matching
    * [[decompress(bytes, encoding, maxBytes)]] for identity. This is the exception to the non-empty
    * and output-bound rules.
    *
    * A source `ChunkStream.pull` failure maps to a [[CompressionError]] whose message contains the
    * encoding and the source error message. A codec or source failure terminates the decompressor;
    * later pulls fail with the same error without pulling the source. `pull` after `close()` fails
    * without pulling the source. The returned decompressor is not thread-safe; callers serialize
    * pulls. No background threads are used.
    *
    * @param stream
    *   the compressed chunk stream
    * @param encoding
    *   the compression encoding to use
    * @param maxBytes
    *   cumulative decompressed byte limit; [[Long.MaxValue]] means unbounded
    * @return
    *   an incremental decompressor or a construction error
    */
  def decompressChunks(
    stream: ChunkStream,
    encoding: ContentEncoding,
    maxBytes: Long
  ): Eru[CompressionError, ChunkDecompressor] = {
    encoding match {
      case ContentEncoding.Gzip =>
        if maxBytes < 0 then Eru.fail(negativeLimitError(maxBytes))
        else
          Eru.defer {
            try Eru.succeed(new GzipChunkDecompressor(stream, maxBytes, new Inflater(true)))
            catch {
              case NonFatal(e) => Eru.fail(streamingExceptionError("gzip", "decompression", e))
            }
          }
      case ContentEncoding.Deflate =>
        if maxBytes < 0 then Eru.fail(negativeLimitError(maxBytes))
        else
          Eru.defer {
            try Eru.succeed(new DeflateChunkDecompressor(stream, maxBytes, new Inflater()))
            catch {
              case NonFatal(e) => Eru.fail(streamingExceptionError("deflate", "decompression", e))
            }
          }
      case ContentEncoding.Identity =>
        if maxBytes < 0 then Eru.fail(negativeLimitError(maxBytes))
        else Eru.defer(Eru.succeed(new IdentityChunkDecompressor(stream)))
      case ContentEncoding.Brotli =>
        if maxBytes < 0 then Eru.fail(negativeLimitError(maxBytes))
        else if !isSupported(ContentEncoding.Brotli) then Eru.fail(brotliUnavailable("decompression"))
        else
          Eru.defer {
            try {
              val wrapper = new DecoderJNI.Wrapper(StreamChunkSize, StreamChunkSize)
              Eru.succeed(new BrotliChunkDecompressor(stream, maxBytes, wrapper))
            } catch {
              case NonFatal(e) => Eru.fail(streamingExceptionError("brotli", "decompression", e))
            }
          }
      case other => Eru.fail(unsupportedStreamingEncoding(other))
    }
  }

  /** Opens an incremental pull-driven compressor over a chunk stream.
    *
    * Supports `Gzip`, `Deflate`, `Brotli`, and `Identity`. `Compress` and custom encodings fail in
    * the returned constructor effect before any source pull; brotli when unavailable fails there
    * too.
    *
    * For gzip, deflate, and brotli, each `pull` returns one non-empty compressed chunk of at most
    * 8192 bytes, or `None` exactly once after the compressed stream is finished. Output is flushed
    * incrementally before the source ends, so the first pull returns compressed bytes without
    * draining the source. A single large source chunk is consumed in bounded slices across pulls;
    * compression has no output cap because compressed output can exceed input. At source end the
    * codec finishes the stream and emits its remaining bytes and trailer, then the next pull
    * returns `None`. Compressing an empty source produces a valid compressed stream on the first
    * pull and `None` on the next.
    *
    * `Identity` is a pass-through over the source stream: chunks are returned unchanged, including
    * empty source chunks. This is the exception to the non-empty rule.
    *
    * A source `ChunkStream.pull` failure maps to a [[CompressionError]] whose message contains the
    * encoding and the source error message. A codec or source failure terminates the compressor;
    * later pulls fail with the same error without pulling the source. `pull` after `close()` fails
    * without pulling the source. The returned compressor is not thread-safe; callers serialize
    * pulls. No background threads are used.
    *
    * @param stream
    *   the uncompressed chunk stream
    * @param encoding
    *   the compression encoding to use
    * @return
    *   an incremental compressor or a construction error
    */
  def compressChunks(
    stream: ChunkStream,
    encoding: ContentEncoding
  ): Eru[CompressionError, ChunkCompressor] = {
    encoding match {
      case ContentEncoding.Gzip =>
        Eru.defer {
          try Eru.succeed(new GzipChunkCompressor(stream))
          catch {
            case NonFatal(e) => Eru.fail(streamingExceptionError("gzip", "compression", e))
          }
        }
      case ContentEncoding.Deflate =>
        Eru.defer {
          try Eru.succeed(new DeflateChunkCompressor(stream))
          catch {
            case NonFatal(e) => Eru.fail(streamingExceptionError("deflate", "compression", e))
          }
        }
      case ContentEncoding.Identity =>
        Eru.defer(Eru.succeed(new IdentityChunkCompressor(stream)))
      case ContentEncoding.Brotli =>
        if !isSupported(ContentEncoding.Brotli) then Eru.fail(brotliUnavailable("compression"))
        else
          Eru.defer {
            try Eru.succeed(new BrotliChunkCompressor(stream))
            catch {
              case NonFatal(e) => Eru.fail(streamingExceptionError("brotli", "compression", e))
            }
          }
      case other => Eru.fail(unsupportedStreamingEncoding(other))
    }
  }

  private final class OutputBuffer {
    private var data: Array[Byte] = new Array[Byte](256)
    private var start: Int = 0
    private var end: Int = 0

    private def size: Int = end - start

    def isEmpty: Boolean = start == end

    private def ensureCapacity(extra: Int): Unit = {
      val needed = size + extra
      if needed > data.length then {
        val next = math.max(data.length * 2, needed)
        val replacement = new Array[Byte](next)
        System.arraycopy(data, start, replacement, 0, size)
        data = replacement
        start = 0
        end = size
      } else if end + extra > data.length then {
        System.arraycopy(data, start, data, 0, size)
        start = 0
        end = size
      }
    }

    def append(byte: Int): Unit = {
      ensureCapacity(1)
      data(end) = byte.toByte
      end += 1
    }

    def append(bytes: Array[Byte], offset: Int, length: Int): Unit = {
      if length > 0 then {
        ensureCapacity(length)
        System.arraycopy(bytes, offset, data, end, length)
        end += length
      }
    }

    def take(maxBytes: Int): Chunk = {
      val n = math.min(maxBytes, size)
      val bytes = new Array[Byte](n)
      System.arraycopy(data, start, bytes, 0, n)
      start += n
      if start == end then {
        start = 0
        end = 0
      }
      Chunk.fromBytes(Bytes.fromArray(bytes))
    }
  }

  private final class OutputBufferStream(buffer: OutputBuffer) extends OutputStream {
    override def write(byte: Int): Unit = buffer.append(byte)

    override def write(bytes: Array[Byte], offset: Int, length: Int): Unit =
      buffer.append(bytes, offset, length)

    override def flush(): Unit = ()

    override def close(): Unit = ()
  }

  private sealed trait DecodeStep
  private object DecodeStep {
    case object Progress extends DecodeStep
    case object NeedInput extends DecodeStep
    case object Done extends DecodeStep
    final case class Failed(error: CompressionError) extends DecodeStep
  }

  private sealed trait DecompressDrain
  private object DecompressDrain {
    final case class Emit(chunk: Chunk) extends DecompressDrain
    case object Complete extends DecompressDrain
    case object PullSource extends DecompressDrain
    final case class Fail(error: CompressionError) extends DecompressDrain
  }

  private abstract class BaseChunkDecompressor(
    initialStream: ChunkStream,
    protected val codecName: String,
    private val maxBytes: Long
  ) extends ChunkDecompressor {
    private var source: ChunkStream = initialStream
    private var sourceDone: Boolean = false
    private var closed: Boolean = false
    private var completed: Boolean = false
    private var terminalError: Option[CompressionError] = None
    private var codecReleased: Boolean = false
    private var delivered: Long = 0L
    private val out: Array[Byte] = new Array[Byte](StreamChunkSize)
    protected var outLen: Int = 0

    protected var inputArray: Array[Byte] = Array.emptyByteArray
    protected var inputPos: Int = 0
    protected var inputLimit: Int = 0

    protected final def hasInput: Boolean = inputPos < inputLimit

    protected final def remainingInput: Int = inputLimit - inputPos

    protected final def isSourceDone: Boolean = sourceDone

    protected final def outSpace: Int = StreamChunkSize - outLen

    protected final def outputArray: Array[Byte] = out

    protected final def readInputByte(): Int = {
      if hasInput then {
        val value = inputArray(inputPos) & 0xff
        inputPos += 1
        value
      } else -1
    }

    protected def decodeStep(): DecodeStep

    protected def releaseCodec(): Unit

    private def releaseCodecOnce(): Unit = {
      if !codecReleased then {
        codecReleased = true
        try releaseCodec()
        catch { case NonFatal(_) => () }
      }
    }

    private def terminalFailure(error: CompressionError): DecompressDrain.Fail = {
      terminalError = Some(error)
      releaseCodecOnce()
      DecompressDrain.Fail(error)
    }

    private def emitChunk(completeAfter: Boolean): DecompressDrain = {
      val produced = outLen.toLong
      if produced > maxBytes - delivered then {
        terminalFailure(streamingLimitError(codecName, maxBytes))
      } else {
        delivered += produced
        val chunk = Chunk.fromBytes(Bytes.fromArray(java.util.Arrays.copyOf(out, outLen)))
        outLen = 0
        if completeAfter then {
          completed = true
          releaseCodecOnce()
        }
        DecompressDrain.Emit(chunk)
      }
    }

    private def drainOnce(): DecompressDrain = {
      outLen = 0
      var done = false
      var result: DecompressDrain = DecompressDrain.Complete
      while !done do {
        decodeStep() match {
          case DecodeStep.Failed(error) =>
            result = terminalFailure(error)
            done = true
          case DecodeStep.Done =>
            if outLen > 0 then result = emitChunk(completeAfter = true)
            else {
              completed = true
              releaseCodecOnce()
              result = DecompressDrain.Complete
            }
            done = true
          case DecodeStep.Progress =>
            if outLen > 0 then {
              result = emitChunk(completeAfter = false)
              done = true
            }
          case DecodeStep.NeedInput =>
            if outLen > 0 then {
              result = emitChunk(completeAfter = false)
              done = true
            } else if sourceDone then {
              result = terminalFailure(
                streamingCodecError(codecName, "decompression", "unexpected end of input")
              )
              done = true
            } else {
              result = DecompressDrain.PullSource
              done = true
            }
        }
      }
      result
    }

    private def runPull(): Eru[CompressionError, Option[Chunk]] =
      Eru.defer {
        drainOnce() match {
          case DecompressDrain.Emit(chunk) => Eru.succeed(Some(chunk))
          case DecompressDrain.Complete => Eru.succeed(None)
          case DecompressDrain.Fail(error) => Eru.fail(error)
          case DecompressDrain.PullSource =>
            source.pull.attempt.flatMap {
              case Result.Success(None) =>
                sourceDone = true
                inputArray = Array.emptyByteArray
                inputPos = 0
                inputLimit = 0
                runPull()
              case Result.Success(Some((chunk, rest))) =>
                source = rest
                inputArray = chunk.bytes.unsafeArray
                inputPos = 0
                inputLimit = inputArray.length
                runPull()
              case Result.Failure(httpError) =>
                val failed = terminalFailure(
                  streamingSourceError(codecName, "decompression", httpError)
                )
                Eru.fail(failed.error)
            }
        }
      }

    final override def pull: Eru[CompressionError, Option[Chunk]] = {
      if closed then Eru.fail(closedCodecError(codecName, "decompressor"))
      else
        terminalError match {
          case Some(error) => Eru.fail(error)
          case None =>
            if completed then Eru.succeed(None)
            else runPull()
        }
    }

    final override def close(): Unit = {
      closed = true
      releaseCodecOnce()
    }
  }

  private enum GzipPhase {
    case HeaderFixed, HeaderExtraLen, HeaderExtra, HeaderName, HeaderComment, HeaderCrc, Inflate, Trailer
  }

  private final class GzipChunkDecompressor(
    initialStream: ChunkStream,
    maxBytes: Long,
    private val inflater: Inflater
  ) extends BaseChunkDecompressor(initialStream, "gzip", maxBytes) {
    import GzipPhase.*

    private var phase: GzipPhase = HeaderFixed
    private var seenMember: Boolean = false
    private val headerFixed: Array[Byte] = new Array[Byte](10)
    private var headerPos: Int = 0
    private var headerFlags: Int = 0
    private var headerExtraRemaining: Int = 0
    private var headerExtraLengthPos: Int = 0
    private var headerExtraLow: Int = 0
    private var headerCrcLo: Int = 0
    private var headerCrcPos: Int = 0
    private val headerCrc: CRC32 = new CRC32()
    private var headerCrcExpected: Int = 0
    private val crc: CRC32 = new CRC32()
    private var memberSize: Long = 0L
    private val trailer: Array[Byte] = new Array[Byte](8)
    private var trailerPos: Int = 0

    private def beginHeader(): Unit = {
      phase = HeaderFixed
      headerPos = 0
      headerFlags = 0
      headerExtraRemaining = 0
      headerExtraLengthPos = 0
      headerExtraLow = 0
      headerCrcPos = 0
      headerCrcExpected = 0
      headerCrc.reset()
    }

    private def beginInflate(): Unit = {
      inflater.reset()
      crc.reset()
      memberSize = 0L
      phase = Inflate
    }

    private def proceedAfterExtra(): Unit = {
      if (headerFlags & 0x08) != 0 then phase = HeaderName
      else if (headerFlags & 0x10) != 0 then phase = HeaderComment
      else if (headerFlags & 0x02) != 0 then {
        headerCrcPos = 0
        phase = HeaderCrc
      } else beginInflate()
    }

    private def proceedAfterName(): Unit = {
      if (headerFlags & 0x10) != 0 then phase = HeaderComment
      else if (headerFlags & 0x02) != 0 then {
        headerCrcPos = 0
        phase = HeaderCrc
      } else beginInflate()
    }

    private def proceedAfterComment(): Unit = {
      if (headerFlags & 0x02) != 0 then {
        headerCrcPos = 0
        phase = HeaderCrc
      } else beginInflate()
    }

    private def decodeError(detail: String): DecodeStep =
      DecodeStep.Failed(streamingCodecError(codecName, "decompression", detail))

    override protected def decodeStep(): DecodeStep = {
      phase match {
        case HeaderFixed =>
          val b = readInputByte()
          if b >= 0 then {
            headerFixed(headerPos) = b.toByte
            headerPos += 1
            headerCrc.update(b)
            if headerPos == 10 then {
              val id1 = headerFixed(0) & 0xff
              val id2 = headerFixed(1) & 0xff
              val method = headerFixed(2) & 0xff
              val flags = headerFixed(3) & 0xff
              if id1 != 0x1f || id2 != 0x8b then decodeError("invalid gzip header magic")
              else if method != 8 then decodeError("unsupported gzip compression method")
              else if (flags & 0xe0) != 0 then decodeError("invalid gzip header flags")
              else {
                headerFlags = flags
                if (flags & 0x04) != 0 then {
                  headerExtraLengthPos = 0
                  headerExtraLow = 0
                  phase = HeaderExtraLen
                } else if (flags & 0x08) != 0 then phase = HeaderName
                else if (flags & 0x10) != 0 then phase = HeaderComment
                else if (flags & 0x02) != 0 then {
                  headerCrcPos = 0
                  phase = HeaderCrc
                } else beginInflate()
                DecodeStep.Progress
              }
            } else DecodeStep.Progress
          } else if isSourceDone then {
            if headerPos == 0 && seenMember then DecodeStep.Done
            else decodeError("truncated gzip header")
          } else DecodeStep.NeedInput

        case HeaderExtraLen =>
          val b = readInputByte()
          if b >= 0 then {
            headerCrc.update(b)
            if headerExtraLengthPos == 0 then {
              headerExtraLow = b
              headerExtraLengthPos = 1
              DecodeStep.Progress
            } else {
              headerExtraRemaining = headerExtraLow | (b << 8)
              headerExtraLengthPos = 2
              if headerExtraRemaining == 0 then {
                proceedAfterExtra()
                DecodeStep.Progress
              } else {
                phase = HeaderExtra
                DecodeStep.Progress
              }
            }
          } else if isSourceDone then decodeError("truncated gzip header extra field")
          else DecodeStep.NeedInput

        case HeaderExtra =>
          var remaining = headerExtraRemaining
          while remaining > 0 && hasInput do {
            val b = readInputByte()
            headerCrc.update(b)
            remaining -= 1
          }
          headerExtraRemaining = remaining
          if remaining == 0 then {
            proceedAfterExtra()
            DecodeStep.Progress
          } else if isSourceDone then decodeError("truncated gzip header extra field")
          else DecodeStep.NeedInput

        case HeaderName =>
          var ended = false
          while !ended && hasInput do {
            val b = readInputByte()
            headerCrc.update(b)
            if b == 0 then ended = true
          }
          if ended then {
            proceedAfterName()
            DecodeStep.Progress
          } else if isSourceDone then decodeError("truncated gzip header file name")
          else DecodeStep.NeedInput

        case HeaderComment =>
          var ended = false
          while !ended && hasInput do {
            val b = readInputByte()
            headerCrc.update(b)
            if b == 0 then ended = true
          }
          if ended then {
            proceedAfterComment()
            DecodeStep.Progress
          } else if isSourceDone then decodeError("truncated gzip header comment")
          else DecodeStep.NeedInput

        case HeaderCrc =>
          val b = readInputByte()
          if b >= 0 then {
            if headerCrcPos == 0 then {
              headerCrcLo = b
              headerCrcPos = 1
              DecodeStep.Progress
            } else {
              headerCrcExpected = headerCrcLo | (b << 8)
              val actual = (headerCrc.getValue & 0xffffL).toInt
              if headerCrcExpected != actual then decodeError("gzip header CRC mismatch")
              else {
                beginInflate()
                DecodeStep.Progress
              }
            }
          } else if isSourceDone then decodeError("truncated gzip header CRC")
          else DecodeStep.NeedInput

        case Inflate =>
          if inflater.finished() then {
            phase = Trailer
            DecodeStep.Progress
          } else {
            if inflater.needsInput() && hasInput then {
              val n = remainingInput
              inflater.setInput(inputArray, inputPos, n)
              inputPos += n
            }
            if inflater.needsInput() && !hasInput then {
              if isSourceDone then decodeError("unexpected end of gzip stream")
              else DecodeStep.NeedInput
            } else {
              val space = outSpace
              val inflated =
                try Right(inflater.inflate(outputArray, outLen, space))
                catch {
                  case e: DataFormatException =>
                    Left(
                      decodeError(
                        s"invalid deflate block: ${Option(e.getMessage).filter(_.nonEmpty).getOrElse("corrupt input")}"
                      )
                    )
                }
              inflated match {
                case Left(step) => step
                case Right(n) =>
                  if n > 0 then {
                    crc.update(outputArray, outLen, n)
                    memberSize += n.toLong
                    outLen += n
                  }
                  if inflater.finished() then {
                    inputPos -= inflater.getRemaining
                    phase = Trailer
                  }
                  if outLen > 0 then DecodeStep.Progress
                  else if phase == Trailer then DecodeStep.Progress
                  else if n == 0 then {
                    if inflater.needsInput() then {
                      if isSourceDone then decodeError("unexpected end of gzip stream")
                      else DecodeStep.NeedInput
                    } else if inflater.needsDictionary() then decodeError("preset dictionary not supported")
                    else decodeError("deflate decompression made no progress")
                  } else DecodeStep.Progress
              }
            }
          }

        case Trailer =>
          val b = readInputByte()
          if b >= 0 then {
            trailer(trailerPos) = b.toByte
            trailerPos += 1
            if trailerPos == 8 then {
              val expectedCrc =
                ((trailer(0) & 0xffL) |
                  ((trailer(1) & 0xffL) << 8) |
                  ((trailer(2) & 0xffL) << 16) |
                  ((trailer(3) & 0xffL) << 24))
              val expectedSize =
                ((trailer(4) & 0xffL) |
                  ((trailer(5) & 0xffL) << 8) |
                  ((trailer(6) & 0xffL) << 16) |
                  ((trailer(7) & 0xffL) << 24))
              if expectedCrc != crc.getValue then decodeError("gzip CRC mismatch")
              else if expectedSize != (memberSize & 0xffffffffL) then decodeError("gzip ISIZE mismatch")
              else {
                seenMember = true
                trailerPos = 0
                beginHeader()
                DecodeStep.Progress
              }
            } else DecodeStep.Progress
          } else if isSourceDone then decodeError("truncated gzip trailer")
          else DecodeStep.NeedInput
      }
    }

    override protected def releaseCodec(): Unit = inflater.end()
  }

  private final class DeflateChunkDecompressor(
    initialStream: ChunkStream,
    maxBytes: Long,
    private val inflater: Inflater
  ) extends BaseChunkDecompressor(initialStream, "deflate", maxBytes) {
    private var finishedPhase: Boolean = false

    private def decodeError(detail: String): DecodeStep =
      DecodeStep.Failed(streamingCodecError(codecName, "decompression", detail))

    override protected def decodeStep(): DecodeStep = {
      if finishedPhase then {
        if hasInput then decodeError("trailing bytes after the deflate stream")
        else if isSourceDone then DecodeStep.Done
        else DecodeStep.NeedInput
      } else {
        if inflater.needsInput() && hasInput then {
          val n = remainingInput
          inflater.setInput(inputArray, inputPos, n)
          inputPos += n
        }
        if inflater.needsInput() && !hasInput then {
          if isSourceDone then decodeError("unexpected end of deflate stream")
          else DecodeStep.NeedInput
        } else {
          val space = outSpace
          val inflated =
            try Right(inflater.inflate(outputArray, outLen, space))
            catch {
              case e: DataFormatException =>
                Left(
                  decodeError(
                    s"invalid deflate block: ${Option(e.getMessage).filter(_.nonEmpty).getOrElse("corrupt input")}"
                  )
                )
            }
          inflated match {
            case Left(step) => step
            case Right(n) =>
              if n > 0 then outLen += n
              if inflater.finished() then {
                inputPos -= inflater.getRemaining
                finishedPhase = true
              }
              if outLen > 0 then DecodeStep.Progress
              else if finishedPhase then DecodeStep.Progress
              else if n == 0 then {
                if inflater.needsInput() then {
                  if isSourceDone then decodeError("unexpected end of deflate stream")
                  else DecodeStep.NeedInput
                } else if inflater.needsDictionary() then decodeError("preset dictionary not supported")
                else decodeError("deflate decompression made no progress")
              } else DecodeStep.Progress
          }
        }
      }
    }

    override protected def releaseCodec(): Unit = inflater.end()
  }

  private final class BrotliChunkDecompressor(
    initialStream: ChunkStream,
    maxBytes: Long,
    private val wrapper: DecoderJNI.Wrapper
  ) extends BaseChunkDecompressor(initialStream, "brotli", maxBytes) {
    private def decodeError(detail: String): DecodeStep =
      DecodeStep.Failed(streamingCodecError(codecName, "decompression", detail))

    override protected def decodeStep(): DecodeStep = {
      wrapper.getStatus match {
        case DecoderJNI.Status.DONE =>
          if hasInput then decodeError("trailing bytes after the brotli stream")
          else if isSourceDone then DecodeStep.Done
          else DecodeStep.NeedInput

        case DecoderJNI.Status.ERROR =>
          decodeError("corrupted or trailing input")

        case DecoderJNI.Status.OK =>
          try {
            wrapper.push(0)
            DecodeStep.Progress
          } catch {
            case NonFatal(e) =>
              DecodeStep.Failed(streamingExceptionError(codecName, "decompression", e))
          }

        case DecoderJNI.Status.NEEDS_MORE_INPUT =>
          if hasInput then {
            val inputBuffer = wrapper.getInputBuffer
            inputBuffer.clear()
            val n = math.min(inputBuffer.remaining(), remainingInput)
            inputBuffer.put(inputArray, inputPos, n)
            inputPos += n
            try {
              wrapper.push(n)
              DecodeStep.Progress
            } catch {
              case NonFatal(e) =>
                DecodeStep.Failed(streamingExceptionError(codecName, "decompression", e))
            }
          } else if isSourceDone then decodeError("unexpected end of input")
          else DecodeStep.NeedInput

        case DecoderJNI.Status.NEEDS_MORE_OUTPUT =>
          val space = outSpace
          if space <= 0 then DecodeStep.Progress
          else {
            try {
              val output = wrapper.pull(space)
              val n = output.remaining()
              if n > 0 then {
                output.get(outputArray, outLen, n)
                outLen += n
                DecodeStep.Progress
              } else if wrapper.getStatus == DecoderJNI.Status.NEEDS_MORE_OUTPUT then
                decodeError("brotli decompression made no progress")
              else DecodeStep.Progress
            } catch {
              case NonFatal(e) =>
                DecodeStep.Failed(streamingExceptionError(codecName, "decompression", e))
            }
          }
      }
    }

    override protected def releaseCodec(): Unit = wrapper.destroy()
  }

  private abstract class BaseIdentityCodec(
    initialStream: ChunkStream,
    private val role: String,
    private val operation: String
  ) {
    private var source: ChunkStream = initialStream
    private var closed: Boolean = false
    private var completed: Boolean = false
    private var terminalError: Option[CompressionError] = None

    final def pullImpl: Eru[CompressionError, Option[Chunk]] = {
      if closed then Eru.fail(closedCodecError("identity", role))
      else
        terminalError match {
          case Some(error) => Eru.fail(error)
          case None =>
            if completed then Eru.succeed(None)
            else
              source.pull.attempt.flatMap {
                case Result.Success(None) =>
                  completed = true
                  Eru.succeed(None)
                case Result.Success(Some((chunk, rest))) =>
                  source = rest
                  Eru.succeed(Some(chunk))
                case Result.Failure(httpError) =>
                  val error = streamingSourceError("identity", operation, httpError)
                  terminalError = Some(error)
                  Eru.fail(error)
              }
        }
    }

    final def closeImpl(): Unit = { closed = true }
  }

  private final class IdentityChunkDecompressor(initialStream: ChunkStream)
      extends BaseIdentityCodec(initialStream, "decompressor", "decompression")
      with ChunkDecompressor {
    override def pull: Eru[CompressionError, Option[Chunk]] = pullImpl
    override def close(): Unit = closeImpl()
  }

  private final class IdentityChunkCompressor(initialStream: ChunkStream)
      extends BaseIdentityCodec(initialStream, "compressor", "compression")
      with ChunkCompressor {
    override def pull: Eru[CompressionError, Option[Chunk]] = pullImpl
    override def close(): Unit = closeImpl()
  }

  private sealed trait CompressDrain
  private object CompressDrain {
    final case class Emit(chunk: Chunk) extends CompressDrain
    case object Complete extends CompressDrain
    case object PullSource extends CompressDrain
    final case class Fail(error: CompressionError) extends CompressDrain
  }

  private abstract class BaseChunkCompressor(
    initialStream: ChunkStream,
    protected val codecName: String
  ) extends ChunkCompressor {
    private var source: ChunkStream = initialStream
    private var sourceDone: Boolean = false
    private var closed: Boolean = false
    private var completed: Boolean = false
    private var terminalError: Option[CompressionError] = None
    private var codecReleased: Boolean = false
    private var encoderFinished: Boolean = false
    private var primed: Boolean = false
    private var currentArray: Array[Byte] = Array.emptyByteArray
    private var currentPos: Int = 0
    private var currentLimit: Int = 0
    protected val output: OutputBuffer = new OutputBuffer()

    protected def feedEncoder(bytes: Array[Byte], offset: Int, length: Int): Unit

    protected def flushEncoder(): Unit

    protected def finishEncoder(): Unit

    protected def releaseEncoder(): Unit

    private def releaseCodecOnce(): Unit = {
      if !codecReleased then {
        codecReleased = true
        try releaseEncoder()
        catch { case NonFatal(_) => () }
      }
    }

    private def terminalFailure(error: CompressionError): CompressDrain.Fail = {
      terminalError = Some(error)
      releaseCodecOnce()
      CompressDrain.Fail(error)
    }

    private def drainOnce(): CompressDrain = {
      var done = false
      var result: CompressDrain = CompressDrain.Complete
      while !done do {
        if primed && !output.isEmpty then {
          result = CompressDrain.Emit(output.take(StreamChunkSize))
          done = true
        } else if sourceDone then {
          if !encoderFinished then {
            try {
              finishEncoder()
              encoderFinished = true
              primed = true
              releaseCodecOnce()
            } catch {
              case NonFatal(e) =>
                result = terminalFailure(streamingExceptionError(codecName, "compression", e))
                done = true
            }
          } else {
            completed = true
            releaseCodecOnce()
            result = CompressDrain.Complete
            done = true
          }
        } else if currentPos < currentLimit then {
          val n = math.min(CompressInputSliceSize, currentLimit - currentPos)
          try {
            feedEncoder(currentArray, currentPos, n)
            currentPos += n
            flushEncoder()
            primed = true
          } catch {
            case NonFatal(e) =>
              result = terminalFailure(streamingExceptionError(codecName, "compression", e))
              done = true
          }
        } else {
          result = CompressDrain.PullSource
          done = true
        }
      }
      result
    }

    private def runPull(): Eru[CompressionError, Option[Chunk]] =
      Eru.defer {
        drainOnce() match {
          case CompressDrain.Emit(chunk) => Eru.succeed(Some(chunk))
          case CompressDrain.Complete => Eru.succeed(None)
          case CompressDrain.Fail(error) => Eru.fail(error)
          case CompressDrain.PullSource =>
            source.pull.attempt.flatMap {
              case Result.Success(None) =>
                sourceDone = true
                currentArray = Array.emptyByteArray
                currentPos = 0
                currentLimit = 0
                runPull()
              case Result.Success(Some((chunk, rest))) =>
                source = rest
                currentArray = chunk.bytes.unsafeArray
                currentPos = 0
                currentLimit = currentArray.length
                runPull()
              case Result.Failure(httpError) =>
                val failed = terminalFailure(
                  streamingSourceError(codecName, "compression", httpError)
                )
                Eru.fail(failed.error)
            }
        }
      }

    final override def pull: Eru[CompressionError, Option[Chunk]] = {
      if closed then Eru.fail(closedCodecError(codecName, "compressor"))
      else
        terminalError match {
          case Some(error) => Eru.fail(error)
          case None =>
            if completed then Eru.succeed(None)
            else runPull()
        }
    }

    final override def close(): Unit = {
      closed = true
      releaseCodecOnce()
    }
  }

  private final class GzipChunkCompressor(initialStream: ChunkStream)
      extends BaseChunkCompressor(initialStream, "gzip") {
    private val gzipOut: GZIPOutputStream =
      new GZIPOutputStream(new OutputBufferStream(output), 512, true)

    override protected def feedEncoder(bytes: Array[Byte], offset: Int, length: Int): Unit =
      gzipOut.write(bytes, offset, length)

    override protected def flushEncoder(): Unit = gzipOut.flush()

    override protected def finishEncoder(): Unit = gzipOut.finish()

    override protected def releaseEncoder(): Unit = gzipOut.close()
  }

  private final class DeflateChunkCompressor(initialStream: ChunkStream)
      extends BaseChunkCompressor(initialStream, "deflate") {
    private val deflater: Deflater = new Deflater()
    private val drainBuffer: Array[Byte] = new Array[Byte](StreamChunkSize)

    override protected def feedEncoder(bytes: Array[Byte], offset: Int, length: Int): Unit =
      deflater.setInput(bytes, offset, length)

    override protected def flushEncoder(): Unit = {
      var n = deflater.deflate(drainBuffer, 0, drainBuffer.length, Deflater.SYNC_FLUSH)
      while n > 0 do {
        output.append(drainBuffer, 0, n)
        n = deflater.deflate(drainBuffer, 0, drainBuffer.length, Deflater.SYNC_FLUSH)
      }
    }

    override protected def finishEncoder(): Unit = {
      deflater.finish()
      while !deflater.finished() do {
        val n = deflater.deflate(drainBuffer)
        if n > 0 then output.append(drainBuffer, 0, n)
        else if !deflater.finished() then throw new IllegalStateException("DEFLATE compression made no progress")
      }
    }

    override protected def releaseEncoder(): Unit = deflater.end()
  }

  private final class BrotliChunkCompressor(initialStream: ChunkStream)
      extends BaseChunkCompressor(initialStream, "brotli") {
    private val brotliOut: BrotliOutputStream =
      new BrotliOutputStream(new OutputBufferStream(output))

    override protected def feedEncoder(bytes: Array[Byte], offset: Int, length: Int): Unit =
      brotliOut.write(bytes, offset, length)

    override protected def flushEncoder(): Unit = brotliOut.flush()

    override protected def finishEncoder(): Unit = brotliOut.close()

    override protected def releaseEncoder(): Unit = brotliOut.close()
  }

  private def compressGzip(bytes: Bytes): Eru[CompressionError, Bytes] = {
    Eru.effect {
      val baos = new ByteArrayOutputStream()
      val gzipOut = new GZIPOutputStream(baos)
      try {
        gzipOut.write(bytes.unsafeArray)
        gzipOut.finish()
        Bytes.fromArray(baos.toByteArray)
      } finally {
        gzipOut.close()
      }
    }.mapError(e =>
      CompressionError(
        s"GZIP compression failed: ${e.getMessage}",
        Some(e.getClass.getSimpleName),
        Some(e)
      )
    )
  }

  private def decompressGzip(bytes: Bytes, maxBytes: Long): Eru[CompressionError, Bytes] = {
    Eru.effect {
      val gzipIn = new GZIPInputStream(new ByteArrayInputStream(bytes.unsafeArray))
      try readBounded(gzipIn, maxBytes, "gzip")
      finally gzipIn.close()
    }.mapError(decompressionError("GZIP"))
  }

  /** DEFLATE compression. Drains the deflater in a loop until it reports the stream finished: raw
    * deflate output can exceed the input for incompressible data (stored blocks add header overhead
    * per 64 KiB block), so a single call into a fixed input-sized buffer would silently truncate
    * the stream.
    */
  private def compressDeflate(bytes: Bytes): Eru[CompressionError, Bytes] = {
    Eru.effect {
      val deflater = new Deflater()
      try {
        deflater.setInput(bytes.unsafeArray)
        deflater.finish()

        val out = new ByteArrayOutputStream()
        val buffer = new Array[Byte](8192)
        while !deflater.finished() do {
          val n = deflater.deflate(buffer)
          if n > 0 then {
            out.write(buffer, 0, n)
          } else if !deflater.finished() then {
            throw new IllegalStateException("DEFLATE compression made no progress")
          }
        }
        Bytes.fromArray(out.toByteArray)
      } finally {
        deflater.end()
      }
    }.mapError(e =>
      CompressionError(
        s"DEFLATE compression failed: ${e.getMessage}",
        Some(e.getClass.getSimpleName),
        Some(e)
      )
    )
  }

  private def decompressDeflate(bytes: Bytes, maxBytes: Long): Eru[CompressionError, Bytes] = {
    Eru.effect {
      val inflater = new Inflater()
      try {
        inflater.setInput(bytes.unsafeArray)

        val baos = new ByteArrayOutputStream()
        val buffer = new Array[Byte](8192)
        var total = 0L
        while !inflater.finished() do {
          val len = inflater.inflate(buffer)
          if len > 0 then {
            total += len
            if total > maxBytes then throw new OutputLimitExceeded("deflate", maxBytes)
            baos.write(buffer, 0, len)
          } else if !inflater.finished() then {
            // No progress and not finished: either the input ran out (truncated stream) or the
            // inflater is wedged. Bail out instead of spinning forever.
            if inflater.needsInput() then
              throw new java.util.zip.DataFormatException(
                "Truncated DEFLATE stream: input exhausted before the final block"
              )
            else
              throw new java.util.zip.DataFormatException(
                "DEFLATE decompression made no progress"
              )
          }
        }
        Bytes.fromArray(baos.toByteArray)
      } finally {
        inflater.end()
      }
    }.mapError(decompressionError("DEFLATE"))
  }

  private def compressBrotli(bytes: Bytes): Eru[CompressionError, Bytes] = {
    if !brotliAvailable then {
      Eru.fail(
        CompressionError(
          "Brotli compression not available on this platform",
          Some("Native library failed to load")
        )
      )
    } else {
      Eru.effect {
        val compressed = Encoder.compress(bytes.unsafeArray)
        Bytes.fromArray(compressed)
      }.mapError(e =>
        CompressionError(
          s"Brotli compression failed: ${e.getMessage}",
          Some(e.getClass.getSimpleName),
          Some(e)
        )
      )
    }
  }

  private def decompressBrotli(bytes: Bytes, maxBytes: Long): Eru[CompressionError, Bytes] = {
    if !brotliAvailable then {
      Eru.fail(
        CompressionError(
          "Brotli decompression not available on this platform",
          Some("Native library failed to load")
        )
      )
    } else {
      Eru.effect {
        val in = new BrotliInputStream(new ByteArrayInputStream(bytes.unsafeArray))
        try readBounded(in, maxBytes, "brotli")
        finally in.close()
      }.mapError(decompressionError("Brotli"))
    }
  }

  /** Error that occurs during compression or decompression.
    *
    * @param message
    *   the error message
    * @param hint
    *   optional hint for resolving the error
    * @param cause
    *   optional underlying exception that caused this error
    */
  final case class CompressionError(
    message: String,
    hint: Option[String] = None,
    cause: Option[Throwable] = None
  )
}
