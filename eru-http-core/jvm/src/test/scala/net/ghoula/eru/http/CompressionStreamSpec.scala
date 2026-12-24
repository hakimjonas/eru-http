package net.ghoula.eru.http

import munit.*

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import scala.collection.mutable.ListBuffer

import net.ghoula.eru.*

import Compression.*
import TestHelpers.*

class CompressionStreamSpec extends FunSuite {

  private val LatencySeconds = 2L
  private val MaxChunkSize = 8192
  private val CapHint = "Pass a larger maxBytes value only for bodies you trust."

  private def bytesOf(value: String): Bytes = Bytes.fromString(value, Charset.UTF8)

  private def codecName(encoding: ContentEncoding): String = encoding match {
    case ContentEncoding.Gzip => "gzip"
    case ContentEncoding.Deflate => "deflate"
    case ContentEncoding.Brotli => "brotli"
    case ContentEncoding.Identity => "identity"
    case other => other.value
  }

  private def requireBrotli(using Location): Unit =
    assume(Compression.isSupported(ContentEncoding.Brotli), "brotli not available on this platform")

  private def streamOfBytes(parts: List[Array[Byte]]): ChunkStream =
    ChunkStream.fromChunks(parts.map(part => Chunk.fromBytes(Bytes.fromArray(part)))*)

  private def chunkedStream(bytes: Bytes, chunkSize: Int): ChunkStream = {
    val array = bytes.toArray
    if array.isEmpty then ChunkStream.empty
    else {
      val parts = array.grouped(chunkSize).toList
      streamOfBytes(parts)
    }
  }

  private def concat(chunks: List[Chunk]): Bytes =
    chunks.foldLeft(Bytes.empty)((acc, chunk) => acc ++ chunk.bytes)

  private def drainDecompressor(decompressor: ChunkDecompressor)(using Location): List[Chunk] = {
    val chunks = ListBuffer.empty[Chunk]
    var done = false
    while !done do {
      decompressor.pull.assertSuccess match {
        case None => done = true
        case Some(chunk) => chunks += chunk
      }
    }
    chunks.toList
  }

  private def drainCompressor(compressor: ChunkCompressor)(using Location): List[Chunk] = {
    val chunks = ListBuffer.empty[Chunk]
    var done = false
    while !done do {
      compressor.pull.assertSuccess match {
        case None => done = true
        case Some(chunk) => chunks += chunk
      }
    }
    chunks.toList
  }

  private def drainDecompressorUntilFailure(
    decompressor: ChunkDecompressor
  ): (List[Chunk], Option[CompressionError]) = {
    val chunks = ListBuffer.empty[Chunk]
    var failure: Option[CompressionError] = None
    var done = false
    while !done do {
      decompressor.pull.attempt.runTest match {
        case Result.Success(Some(chunk)) => chunks += chunk
        case Result.Success(None) => done = true
        case Result.Failure(error) =>
          failure = Some(error)
          done = true
      }
    }
    (chunks.toList, failure)
  }

  private def assertBoundedChunks(chunks: List[Chunk], label: String)(using Location): Unit = {
    chunks.zipWithIndex.foreach { case (chunk, index) =>
      assert(chunk.nonEmpty, s"$label chunk $index must be non-empty")
      assert(chunk.size <= MaxChunkSize, s"$label chunk $index size ${chunk.size} exceeds $MaxChunkSize")
    }
  }

  private def decompressChunksCollect(
    compressed: Bytes,
    encoding: ContentEncoding,
    maxBytes: Long = Compression.DefaultMaxBytes,
    chunkSize: Int = 1024
  )(using Location): List[Chunk] = {
    val decompressor =
      Compression.decompressChunks(chunkedStream(compressed, chunkSize), encoding, maxBytes).assertSuccess
    try drainDecompressor(decompressor)
    finally decompressor.close()
  }

  private def assertFailureNames(
    error: CompressionError,
    encoding: ContentEncoding,
    detail: String = ""
  )(using Location): Unit = {
    val name = codecName(encoding)
    assert(
      error.message.toLowerCase.contains(name),
      s"expected error to contain '$name', got: ${error.message}"
    )
    assert(
      error.message.toLowerCase.contains("decompression failed"),
      s"expected error to mention decompression failure, got: ${error.message}"
    )
    if detail.nonEmpty then assert(error.message.contains(detail), error.message)
  }

  private def assertCapFailure(
    error: CompressionError,
    encoding: ContentEncoding,
    limit: Long
  )(using Location): Unit = {
    val name = codecName(encoding)
    assert(error.message.toLowerCase.contains(name), error.message)
    assert(error.message.contains(limit.toString), error.message)
    assert(error.message.contains(s"output exceeds the $limit-byte limit"), error.message)
    assertEquals(error.hint, Some(CapHint))
  }

  private def flipByte(bytes: Bytes, index: Int): Bytes = {
    val array = bytes.toArray
    array(index) = (array(index) ^ 0xff).toByte
    Bytes.fromArray(array)
  }

  private def setByte(bytes: Bytes, index: Int, value: Byte): Bytes = {
    val array = bytes.toArray
    array(index) = value
    Bytes.fromArray(array)
  }

  private def countingFailStream(counter: AtomicInteger, message: String): ChunkStream =
    ChunkStream.eval(Eru.effectTotal {
      counter.incrementAndGet()
      ChunkStream.fail(HttpError.NetworkError(message))
    })

  private def latchGatedChunk(
    pulls: AtomicInteger,
    timedOut: AtomicBoolean,
    release: CountDownLatch,
    body: => ChunkStream
  ): ChunkStream =
    ChunkStream.eval(Eru.effectTotal {
      pulls.incrementAndGet()
      if release.await(LatencySeconds, TimeUnit.SECONDS) then body
      else {
        timedOut.set(true)
        ChunkStream.fail(HttpError.NetworkError("latch-gated chunk was pulled early"))
      }
    })

  private def testPayload: Bytes = bytesOf("The quick brown fox jumps over the lazy dog. " * 50)

  private def binaryPayload: Bytes =
    Bytes.fromArray((0 to 255).map(_.toByte).toArray ++ (0 to 255).map(_.toByte).toArray)

  private def largeCompressiblePayload: Bytes =
    Bytes.fromArray(Array.fill(1024 * 1024)('a'.toByte))

  test("decompressChunks round-trips and matches whole-body decompression across encodings") {
    val cases: List[(String, Bytes)] = List(
      "text" -> testPayload,
      "binary" -> binaryPayload,
      "empty" -> Bytes.empty,
      "large-compressible" -> largeCompressiblePayload
    )
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      cases.foreach { case (label, original) =>
        val compressed = Compression.compress(original, encoding).assertSuccess
        val whole = Compression.decompress(compressed, encoding).assertSuccess
        val chunks = decompressChunksCollect(compressed, encoding, chunkSize = 997)
        assertBoundedChunks(chunks, s"${codecName(encoding)} $label")
        val decoded = concat(chunks)
        assertEquals(decoded, whole, s"${codecName(encoding)} $label output differs from whole-body")
        assertEquals(decoded, original, s"${codecName(encoding)} $label output differs from original")
      }
    }
  }

  test("decompressChunks handles every two-chunk split and one-byte chunks") {
    val original = bytesOf("split this compressed payload at every single byte boundary")
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val compressed = Compression.compress(original, encoding).assertSuccess
      val array = compressed.toArray
      for i <- 0 to array.length do {
        val stream = streamOfBytes(List(array.slice(0, i), array.slice(i, array.length)))
        val decompressor = Compression.decompressChunks(stream, encoding).assertSuccess
        val chunks = try drainDecompressor(decompressor)
        finally decompressor.close()
        assertBoundedChunks(chunks, s"${codecName(encoding)} split $i")
        assertEquals(concat(chunks), original, s"${codecName(encoding)} two-chunk split at $i")
      }
      val singleByteChunks = array.toList.map(byte => Array(byte))
      val decompressor =
        Compression.decompressChunks(streamOfBytes(singleByteChunks), encoding).assertSuccess
      val chunks = try drainDecompressor(decompressor)
      finally decompressor.close()
      assertBoundedChunks(chunks, s"${codecName(encoding)} single-byte")
      assertEquals(concat(chunks), original, s"${codecName(encoding)} one-byte chunks")
    }
  }

  test("decompressChunks emits output before pulling the next source chunk") {
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val compressed = Compression.compress(bytesOf("one"), encoding).assertSuccess
      val secondPulls = new AtomicInteger(0)
      val timedOut = new AtomicBoolean(false)
      val release = new CountDownLatch(1)
      val second = latchGatedChunk(secondPulls, timedOut, release, ChunkStream.empty)
      val stream = ChunkStream.fromBytes(compressed) ++ second
      val decompressor = Compression.decompressChunks(stream, encoding).assertSuccess
      try {
        val firstChunk = decompressor.pull.assertSuccess
        val pulledBeforeRelease = secondPulls.get()
        val timedOutBeforeRelease = timedOut.get()
        release.countDown()
        assertEquals(pulledBeforeRelease, 0, s"${codecName(encoding)} pulled the next source chunk early")
        assertEquals(timedOutBeforeRelease, false, s"${codecName(encoding)} blocked on the next source chunk")
        assertEquals(firstChunk.map(_.asString(Charset.UTF8)), Some("one"))
        val rest = drainDecompressor(decompressor)
        assertBoundedChunks(rest, s"${codecName(encoding)} latch drain")
        assertEquals(concat(firstChunk.toList ++ rest), bytesOf("one"))
      } finally {
        release.countDown()
        decompressor.close()
      }
    }
  }

  test("compressChunks emits compressed output before pulling the next source chunk") {
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val secondPulls = new AtomicInteger(0)
      val timedOut = new AtomicBoolean(false)
      val release = new CountDownLatch(1)
      val second = latchGatedChunk(
        secondPulls,
        timedOut,
        release,
        ChunkStream.fromBytes(bytesOf("two"))
      )
      val stream = ChunkStream.fromBytes(bytesOf("one")) ++ second
      val compressor = Compression.compressChunks(stream, encoding).assertSuccess
      try {
        val firstChunk = compressor.pull.assertSuccess
        val pulledBeforeRelease = secondPulls.get()
        val timedOutBeforeRelease = timedOut.get()
        release.countDown()
        assertEquals(pulledBeforeRelease, 0, s"${codecName(encoding)} pulled the next source chunk early")
        assertEquals(timedOutBeforeRelease, false, s"${codecName(encoding)} blocked on the next source chunk")
        assert(firstChunk.exists(_.nonEmpty), s"${codecName(encoding)} first pull must be non-empty")
        assert(firstChunk.exists(_.size <= MaxChunkSize))
        val rest = drainCompressor(compressor)
        val allChunks = firstChunk.toList ++ rest
        assertBoundedChunks(allChunks, s"${codecName(encoding)} compression latch")
        val compressed = concat(allChunks)
        val decoded = Compression.decompress(compressed, encoding).assertSuccess
        assertEquals(decoded, bytesOf("onetwo"), s"${codecName(encoding)} streamed output must decode")
      } finally {
        release.countDown()
        compressor.close()
      }
    }
  }

  test("decompressChunks enforces exact caps and rejects cap plus one") {
    val original = bytesOf("cap boundary payload " * 1000)
    val length = original.length.toLong
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val compressed = Compression.compress(original, encoding).assertSuccess

      val exact = decompressChunksCollect(compressed, encoding, maxBytes = length)
      assertBoundedChunks(exact, s"${codecName(encoding)} exact cap")
      assertEquals(concat(exact), original, s"${codecName(encoding)} exact cap output")
      val exactDecompressor = Compression
        .decompressChunks(ChunkStream.fromBytes(compressed), encoding, length)
        .assertSuccess
      try {
        val delivered = drainDecompressor(exactDecompressor)
        assertEquals(concat(delivered), original)
        assertEquals(exactDecompressor.pull.assertSuccess, None)
      } finally exactDecompressor.close()

      val limit = length - 1
      val decompressor = Compression
        .decompressChunks(ChunkStream.fromBytes(compressed), encoding, limit)
        .assertSuccess
      try {
        val (chunks, failure) = drainDecompressorUntilFailure(decompressor)
        assertBoundedChunks(chunks, s"${codecName(encoding)} cap+1")
        assert(deliveredLength(chunks) <= limit, s"${codecName(encoding)} delivered beyond the cap")
        val error = failure.getOrElse(fail(s"${codecName(encoding)} cap+1 did not fail"))
        assertCapFailure(error, encoding, limit)
      } finally decompressor.close()
    }
  }

  private def deliveredLength(chunks: List[Chunk]): Long =
    chunks.foldLeft(0L)((total, chunk) => total + chunk.size.toLong)

  test("decompressChunks cap zero accepts empty output and rejects non-empty output") {
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val emptyCompressed = Compression.compress(Bytes.empty, encoding).assertSuccess
      val decompressor =
        Compression.decompressChunks(ChunkStream.fromBytes(emptyCompressed), encoding, 0L).assertSuccess
      try {
        assertEquals(decompressor.pull.assertSuccess, None)
        assertEquals(decompressor.pull.assertSuccess, None)
      } finally decompressor.close()

      val nonEmptyCompressed = Compression.compress(bytesOf("x"), encoding).assertSuccess
      val limited =
        Compression.decompressChunks(ChunkStream.fromBytes(nonEmptyCompressed), encoding, 0L).assertSuccess
      try {
        val (chunks, failure) = drainDecompressorUntilFailure(limited)
        assertEquals(chunks, Nil)
        val error = failure.getOrElse(fail(s"${codecName(encoding)} cap 0 non-empty did not fail"))
        assertCapFailure(error, encoding, 0L)
      } finally limited.close()
    }
  }

  test("decompressChunks bounds compressed decompression bombs and every emitted chunk") {
    val bombLimit = 64L * 1024
    val zeros = Bytes.fromArray(new Array[Byte](1024 * 1024))
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val compressed = Compression.compress(zeros, encoding).assertSuccess
      assert(compressed.length < 4096, s"${codecName(encoding)} bomb should be under 4 KiB")
      val decompressor =
        Compression.decompressChunks(ChunkStream.fromBytes(compressed), encoding, bombLimit).assertSuccess
      try {
        val (chunks, failure) = drainDecompressorUntilFailure(decompressor)
        assertBoundedChunks(chunks, s"${codecName(encoding)} bomb")
        assert(deliveredLength(chunks) <= bombLimit, s"${codecName(encoding)} bomb delivered past the cap")
        val error = failure.getOrElse(fail(s"${codecName(encoding)} bomb did not fail"))
        assertCapFailure(error, encoding, bombLimit)
      } finally decompressor.close()
    }
  }

  test("decompressChunks decodes concatenated gzip members including empty members") {
    val first = Compression.compress(bytesOf("first "), ContentEncoding.Gzip).assertSuccess
    val second = Compression.compress(bytesOf("second"), ContentEncoding.Gzip).assertSuccess
    val emptyMember = Compression.compress(Bytes.empty, ContentEncoding.Gzip).assertSuccess
    val combined = first ++ emptyMember ++ second ++ emptyMember
    val decompressor =
      Compression.decompressChunks(chunkedStream(combined, chunkSize = 5), ContentEncoding.Gzip).assertSuccess
    val chunks = try drainDecompressor(decompressor)
    finally decompressor.close()
    assertBoundedChunks(chunks, "concatenated gzip")
    assertEquals(concat(chunks), bytesOf("first second"))
  }

  test("decompressChunks rejects trailing bytes after the final stream for every encoding") {
    val original = bytesOf("payload with trailing bytes")
    val trailing = bytesOf("trailing-bytes")
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val compressed = Compression.compress(original, encoding).assertSuccess

      val singleStream = ChunkStream.fromBytes(compressed ++ trailing)
      val single = Compression.decompressChunks(singleStream, encoding).assertSuccess
      try {
        val (_, failure) = drainDecompressorUntilFailure(single)
        val error = failure.getOrElse(fail(s"${codecName(encoding)} trailing bytes in one chunk did not fail"))
        assertFailureNames(error, encoding)
      } finally single.close()

      val splitStream = ChunkStream.fromBytes(compressed) ++ ChunkStream.fromBytes(trailing)
      val split = Compression.decompressChunks(splitStream, encoding).assertSuccess
      try {
        val (_, failure) = drainDecompressorUntilFailure(split)
        val error = failure.getOrElse(fail(s"${codecName(encoding)} trailing bytes in later chunk did not fail"))
        assertFailureNames(error, encoding)
      } finally split.close()
    }
  }

  test("decompressChunks fails on truncated streams for every encoding") {
    val original = bytesOf("payload that compresses well. " * 100)
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val compressed = Compression.compress(original, encoding).assertSuccess
      val array = compressed.toArray
      val lengths = List(array.length - 1, array.length - 4, math.max(1, array.length / 2)).distinct
      lengths.foreach { length =>
        val truncated = Bytes.fromArray(array.take(length))
        val decompressor =
          Compression.decompressChunks(ChunkStream.fromBytes(truncated), encoding).assertSuccess
        try {
          val (chunks, failure) = drainDecompressorUntilFailure(decompressor)
          assertBoundedChunks(chunks, s"${codecName(encoding)} truncated $length")
          val error = failure.getOrElse(fail(s"${codecName(encoding)} truncation at $length returned clean end"))
          assertFailureNames(error, encoding)
        } finally decompressor.close()
      }
    }
  }

  test("decompressChunks fails on corrupt headers, checksums, and payloads") {
    val original = bytesOf("payload for corruption checks " * 100)

    val gzip = Compression.compress(original, ContentEncoding.Gzip).assertSuccess
    val corruptGzipCases = List(
      "header" -> setByte(gzip, 0, 0x00.toByte),
      "crc" -> flipByte(gzip, gzip.length - 8),
      "isize" -> flipByte(gzip, gzip.length - 1)
    )
    corruptGzipCases.foreach { case (label, corrupted) =>
      val decompressor =
        Compression.decompressChunks(ChunkStream.fromBytes(corrupted), ContentEncoding.Gzip).assertSuccess
      try {
        val (_, failure) = drainDecompressorUntilFailure(decompressor)
        val error = failure.getOrElse(fail(s"corrupt gzip $label returned clean end"))
        assertFailureNames(error, ContentEncoding.Gzip)
      } finally decompressor.close()
    }

    val deflate = Compression.compress(original, ContentEncoding.Deflate).assertSuccess
    val corruptDeflateCases = List(
      "header" -> setByte(deflate, 0, 0x00.toByte),
      "checksum" -> flipByte(deflate, deflate.length - 1),
      "payload" -> flipByte(deflate, math.max(2, deflate.length / 2))
    )
    corruptDeflateCases.foreach { case (label, corrupted) =>
      val decompressor =
        Compression.decompressChunks(ChunkStream.fromBytes(corrupted), ContentEncoding.Deflate).assertSuccess
      try {
        val (_, failure) = drainDecompressorUntilFailure(decompressor)
        val error = failure.getOrElse(fail(s"corrupt deflate $label returned clean end"))
        assertFailureNames(error, ContentEncoding.Deflate)
      } finally decompressor.close()
    }

    if Compression.isSupported(ContentEncoding.Brotli) then {
      val brotli = Compression.compress(original, ContentEncoding.Brotli).assertSuccess
      val corruptBrotliCases = List(
        "header" -> setByte(brotli, 0, 0xff.toByte),
        "payload" -> flipByte(brotli, math.max(0, brotli.length / 2))
      )
      corruptBrotliCases.foreach { case (label, corrupted) =>
        val decompressor =
          Compression.decompressChunks(ChunkStream.fromBytes(corrupted), ContentEncoding.Brotli).assertSuccess
        try {
          val (_, failure) = drainDecompressorUntilFailure(decompressor)
          val error = failure.getOrElse(fail(s"corrupt brotli $label returned clean end"))
          assertFailureNames(error, ContentEncoding.Brotli)
        } finally decompressor.close()
      }
    } else requireBrotli
  }

  test("empty compressed input fails for gzip, deflate, and brotli matching whole-body baseline") {
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val baseline = Compression.decompress(Bytes.empty, encoding)
      assert(baseline.isFailure, s"${codecName(encoding)} whole-body empty input baseline should fail")
      val decompressor = Compression.decompressChunks(ChunkStream.empty, encoding).assertSuccess
      try {
        val error = decompressor.pull.assertFailure
        assertFailureNames(error, encoding)
      } finally decompressor.close()
    }
  }

  test("compressChunks handles an empty source and produces a valid stream on the first pull") {
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val compressor = Compression.compressChunks(ChunkStream.empty, encoding).assertSuccess
      try {
        val first = compressor.pull.assertSuccess
        assert(first.exists(_.nonEmpty), s"${codecName(encoding)} empty compression first pull must be non-empty")
        assert(first.exists(_.size <= MaxChunkSize))
        assertEquals(compressor.pull.assertSuccess, None)
        assertEquals(compressor.pull.assertSuccess, None)
        val compressed = concat(first.toList)
        assertEquals(Compression.decompress(compressed, encoding).assertSuccess, Bytes.empty)
        val decompressor =
          Compression.decompressChunks(ChunkStream.fromBytes(compressed), encoding, 0L).assertSuccess
        try assertEquals(decompressor.pull.assertSuccess, None)
        finally decompressor.close()
      } finally compressor.close()
    }
  }

  test("identity chunk APIs pass source chunks through unchanged and ignore maxBytes") {
    val sourceChunks = List(
      Chunk.fromBytes(bytesOf("alpha")),
      Chunk.empty,
      Chunk.fromBytes(bytesOf("beta-gamma")),
      Chunk.empty
    )
    def freshStream: ChunkStream = ChunkStream.fromChunks(sourceChunks*)

    val decompressor =
      Compression.decompressChunks(freshStream, ContentEncoding.Identity, maxBytes = 1L).assertSuccess
    try {
      val decompressed = drainDecompressor(decompressor)
      assertEquals(decompressed, sourceChunks)
      assertEquals(decompressor.pull.assertSuccess, None)
    } finally decompressor.close()

    val compressor = Compression.compressChunks(freshStream, ContentEncoding.Identity).assertSuccess
    try {
      val compressed = drainCompressor(compressor)
      assertEquals(compressed, sourceChunks)
      assertEquals(compressor.pull.assertSuccess, None)
    } finally compressor.close()

    val emptyDecompressor = Compression.decompressChunks(ChunkStream.empty, ContentEncoding.Identity).assertSuccess
    try assertEquals(emptyDecompressor.pull.assertSuccess, None)
    finally emptyDecompressor.close()
    val emptyCompressor = Compression.compressChunks(ChunkStream.empty, ContentEncoding.Identity).assertSuccess
    try assertEquals(emptyCompressor.pull.assertSuccess, None)
    finally emptyCompressor.close()
  }

  test("chunk constructors reject unsupported encodings before pulling the source") {
    val unsupported = List(ContentEncoding.Compress, ContentEncoding.Custom("x-custom"))
    unsupported.foreach { encoding =>
      val decPulls = new AtomicInteger(0)
      val decStream = ChunkStream.eval(Eru.effectTotal {
        decPulls.incrementAndGet()
        ChunkStream.fromBytes(bytesOf("source"))
      })
      val decError = Compression.decompressChunks(decStream, encoding).assertFailure
      assertEquals(decError.message, s"Unsupported compression/decompression encoding: ${encoding.value}")
      assertEquals(decPulls.get(), 0)

      val compPulls = new AtomicInteger(0)
      val compStream = ChunkStream.eval(Eru.effectTotal {
        compPulls.incrementAndGet()
        ChunkStream.fromBytes(bytesOf("source"))
      })
      val compError = Compression.compressChunks(compStream, encoding).assertFailure
      assertEquals(compError.message, s"Unsupported compression/decompression encoding: ${encoding.value}")
      assertEquals(compPulls.get(), 0)
    }
  }

  test("chunk decompression rejects negative maxBytes before pulling the source") {
    List(
      ContentEncoding.Gzip,
      ContentEncoding.Deflate,
      ContentEncoding.Brotli,
      ContentEncoding.Identity
    ).foreach { encoding =>
      val pulls = new AtomicInteger(0)
      val stream = ChunkStream.eval(Eru.effectTotal {
        pulls.incrementAndGet()
        ChunkStream.fromBytes(bytesOf("source"))
      })
      val error = Compression.decompressChunks(stream, encoding, -1L).assertFailure
      assert(error.message.contains("maxBytes must be non-negative"), error.message)
      assertEquals(pulls.get(), 0)
    }
  }

  test("brotli construction follows platform availability before pulling the source") {
    if Compression.isSupported(ContentEncoding.Brotli) then {
      val decPulls = new AtomicInteger(0)
      val decStream = ChunkStream.eval(Eru.effectTotal {
        decPulls.incrementAndGet()
        ChunkStream.empty
      })
      val decompressor = Compression.decompressChunks(decStream, ContentEncoding.Brotli).assertSuccess
      try assertEquals(decPulls.get(), 0)
      finally decompressor.close()

      val compPulls = new AtomicInteger(0)
      val compStream = ChunkStream.eval(Eru.effectTotal {
        compPulls.incrementAndGet()
        ChunkStream.empty
      })
      val compressor = Compression.compressChunks(compStream, ContentEncoding.Brotli).assertSuccess
      try assertEquals(compPulls.get(), 0)
      finally compressor.close()
    } else {
      val decPulls = new AtomicInteger(0)
      val decStream = ChunkStream.eval(Eru.effectTotal {
        decPulls.incrementAndGet()
        ChunkStream.fromBytes(bytesOf("source"))
      })
      val decError = Compression.decompressChunks(decStream, ContentEncoding.Brotli).assertFailure
      assertEquals(decError.message, "Brotli decompression not available on this platform")
      assertEquals(decError.hint, Some("Native library failed to load"))
      assertEquals(decPulls.get(), 0)

      val compPulls = new AtomicInteger(0)
      val compStream = ChunkStream.eval(Eru.effectTotal {
        compPulls.incrementAndGet()
        ChunkStream.fromBytes(bytesOf("source"))
      })
      val compError = Compression.compressChunks(compStream, ContentEncoding.Brotli).assertFailure
      assertEquals(compError.message, "Brotli compression not available on this platform")
      assertEquals(compError.hint, Some("Native library failed to load"))
      assertEquals(compPulls.get(), 0)
    }
  }

  test("chunk decompressor maps source failures and stops pulling") {
    List(
      ContentEncoding.Gzip,
      ContentEncoding.Deflate,
      ContentEncoding.Brotli,
      ContentEncoding.Identity
    ).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val pulls = new AtomicInteger(0)
      val decompressor =
        Compression.decompressChunks(countingFailStream(pulls, "boom"), encoding).assertSuccess
      try {
        val error = decompressor.pull.assertFailure
        assert(error.message.contains(codecName(encoding)), error.message)
        assert(error.message.contains("boom"), error.message)
        assertEquals(pulls.get(), 1)
        val repeated = decompressor.pull.assertFailure
        assertEquals(repeated.message, error.message)
        assertEquals(pulls.get(), 1)
      } finally decompressor.close()
    }
  }

  test("chunk compressor maps source failures and stops pulling") {
    List(
      ContentEncoding.Gzip,
      ContentEncoding.Deflate,
      ContentEncoding.Brotli,
      ContentEncoding.Identity
    ).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val pulls = new AtomicInteger(0)
      val compressor = Compression.compressChunks(countingFailStream(pulls, "boom"), encoding).assertSuccess
      try {
        val error = compressor.pull.assertFailure
        assert(error.message.contains(codecName(encoding)), error.message)
        assert(error.message.contains("boom"), error.message)
        assertEquals(pulls.get(), 1)
        val repeated = compressor.pull.assertFailure
        assertEquals(repeated.message, error.message)
        assertEquals(pulls.get(), 1)
      } finally compressor.close()
    }
  }

  test("close before draining fails later pulls without pulling the source and close is idempotent") {
    val gzip = Compression.compress(bytesOf("one"), ContentEncoding.Gzip).assertSuccess

    val decPulls = new AtomicInteger(0)
    val decSource = ChunkStream.fromBytes(gzip) ++ ChunkStream.eval(Eru.effectTotal {
      decPulls.incrementAndGet()
      ChunkStream.fromBytes(bytesOf("tail"))
    })
    val decompressor = Compression.decompressChunks(decSource, ContentEncoding.Gzip).assertSuccess
    val firstDecoded = decompressor.pull.assertSuccess
    assertEquals(firstDecoded.map(_.asString(Charset.UTF8)), Some("one"))
    decompressor.close()
    decompressor.close()
    val decClosedError = decompressor.pull.assertFailure
    assert(decClosedError.message.contains("closed"), decClosedError.message)
    assertEquals(decPulls.get(), 0)

    val compPulls = new AtomicInteger(0)
    val compSource = ChunkStream.fromBytes(bytesOf("one")) ++ ChunkStream.eval(Eru.effectTotal {
      compPulls.incrementAndGet()
      ChunkStream.fromBytes(bytesOf("tail"))
    })
    val compressor = Compression.compressChunks(compSource, ContentEncoding.Gzip).assertSuccess
    val firstCompressed = compressor.pull.assertSuccess
    assert(firstCompressed.exists(_.nonEmpty))
    compressor.close()
    compressor.close()
    val compClosedError = compressor.pull.assertFailure
    assert(compClosedError.message.contains("closed"), compClosedError.message)
    assertEquals(compPulls.get(), 0)
  }

  test("close after clean completion or failure is idempotent and pull after close fails") {
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val compressed = Compression.compress(bytesOf("complete"), encoding).assertSuccess
      val decompressor =
        Compression.decompressChunks(ChunkStream.fromBytes(compressed), encoding).assertSuccess
      val chunks = drainDecompressor(decompressor)
      assertEquals(concat(chunks), bytesOf("complete"))
      decompressor.close()
      decompressor.close()
      val error = decompressor.pull.assertFailure
      assert(error.message.contains("closed"), error.message)

      val compressor = Compression.compressChunks(ChunkStream.fromBytes(bytesOf("complete")), encoding).assertSuccess
      val compressedOut = concat(drainCompressor(compressor))
      assertEquals(Compression.decompress(compressedOut, encoding).assertSuccess, bytesOf("complete"))
      compressor.close()
      compressor.close()
      val compError = compressor.pull.assertFailure
      assert(compError.message.contains("closed"), compError.message)
    }

    val failingPulls = new AtomicInteger(0)
    val failing = Compression
      .decompressChunks(countingFailStream(failingPulls, "boom"), ContentEncoding.Gzip)
      .assertSuccess
    failing.pull.assertFailure
    failing.close()
    failing.close()
    assert(failing.pull.assertFailure.message.contains("closed"))
    assertEquals(failingPulls.get(), 1)
  }

  test("large single source chunks stream in bounded chunks and round-trip") {
    val input = new Array[Byte](1024 * 1024)
    new java.util.Random(42).nextBytes(input)
    val original = Bytes.fromArray(input)
    List(ContentEncoding.Gzip, ContentEncoding.Deflate, ContentEncoding.Brotli).foreach { encoding =>
      if encoding == ContentEncoding.Brotli then requireBrotli
      val compressor =
        Compression.compressChunks(ChunkStream.single(Chunk.fromBytes(original)), encoding).assertSuccess
      val compressedChunks = try drainCompressor(compressor)
      finally compressor.close()
      assertBoundedChunks(compressedChunks, s"${codecName(encoding)} large compression")
      assert(compressedChunks.length > 1, s"${codecName(encoding)} large input must span multiple pulls")
      val compressed = concat(compressedChunks)

      val decompressor =
        Compression.decompressChunks(ChunkStream.single(Chunk.fromBytes(compressed)), encoding).assertSuccess
      val decompressedChunks = try drainDecompressor(decompressor)
      finally decompressor.close()
      assertBoundedChunks(decompressedChunks, s"${codecName(encoding)} large decompression")
      assert(decompressedChunks.length > 1, s"${codecName(encoding)} large output must span multiple pulls")
      assertEquals(concat(decompressedChunks), original, s"${codecName(encoding)} large round-trip")
    }
  }

  test("two-argument decompressChunks decodes under the default cap") {
    val original = testPayload
    val compressed = Compression.compress(original, ContentEncoding.Gzip).assertSuccess
    val decompressor =
      Compression.decompressChunks(ChunkStream.fromBytes(compressed), ContentEncoding.Gzip).assertSuccess
    val chunks = try drainDecompressor(decompressor)
    finally decompressor.close()
    assertEquals(concat(chunks), original)
  }
}
