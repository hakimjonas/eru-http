package net.ghoula.eru.http

import munit.FunSuite

import TestHelpers.*

class HeadersSpec extends FunSuite {

  test("Headers.toList preserves duplicate values in insertion order") {
    val headers = Headers.empty
      .add("Set-Cookie", "a=1")
      .assertSuccess
      .add("Set-Cookie", "b=2")
      .assertSuccess
      .add("Connection", "X-Hop")
      .assertSuccess
      .add("Connection", "close")
      .assertSuccess
      .add("te", "trailers")
      .assertSuccess
      .add("te", "gzip")
      .assertSuccess

    assertEquals(headers.getFirst("Set-Cookie").map(_.value), Some("a=1"))
    assertEquals(headers.get("Set-Cookie").map(_.map(_.value)), Some(List("a=1", "b=2")))
    assertEquals(headers.get("connection").map(_.map(_.value)), Some(List("X-Hop", "close")))
    assertEquals(headers.get("TE").map(_.map(_.value)), Some(List("trailers", "gzip")))

    val expected = List(
      ("Connection", "X-Hop"),
      ("Connection", "close"),
      ("Set-Cookie", "a=1"),
      ("Set-Cookie", "b=2"),
      ("te", "trailers"),
      ("te", "gzip")
    )
    assertEquals(headers.toList, expected)

    val seen = List.newBuilder[(String, String)]
    headers.foreach((name, value) => seen += ((name, value)))
    assertEquals(seen.result(), expected)

    assertEquals(
      headers.toString,
      "Connection: X-Hop\nConnection: close\nSet-Cookie: a=1\nSet-Cookie: b=2\nte: trailers\nte: gzip"
    )
  }

  test("Headers.toList groups mixed-case names and keeps deterministic distinct-name order") {
    val headers = Headers.empty
      .add("X-Dup", "one")
      .assertSuccess
      .add("x-dup", "two")
      .assertSuccess
      .add("Z-Last", "z")
      .assertSuccess
      .add("A-First", "a")
      .assertSuccess
      .add("a-first", "b")
      .assertSuccess

    val expected = List(
      ("A-First", "a"),
      ("A-First", "b"),
      ("X-Dup", "one"),
      ("X-Dup", "two"),
      ("Z-Last", "z")
    )
    assertEquals(headers.toList, expected)
    assertEquals(headers.getFirst("a-first").map(_.value), Some("a"))
    assertEquals(headers.get("x-dup").map(_.map(_.value)), Some(List("one", "two")))
  }

  test("Headers multi-value accessors and mutators keep their contracts") {
    val base = Headers.empty
      .add("X-Multi", "1")
      .assertSuccess
      .add("X-Multi", "2")
      .assertSuccess

    assert(base.contains("x-multi"))
    assertEquals(base.size, 1)
    assert(!base.isEmpty)
    assert(base.nonEmpty)
    assertEquals(base.get("X-Multi").map(_.map(_.value)), Some(List("1", "2")))
    assertEquals(base.getFirst("X-Multi").map(_.value), Some("1"))

    val replaced = base.set("X-Multi", "only").assertSuccess
    assertEquals(replaced.toList, List(("X-Multi", "only")))

    val removed = base.remove("x-multi")
    assert(removed.isEmpty)
    assertEquals(removed.toList, Nil)

    val appended = base ++ Headers.empty
      .add("X-Multi", "3")
      .assertSuccess
      .add("X-Other", "v")
      .assertSuccess
    assertEquals(
      appended.toList,
      List(("X-Multi", "1"), ("X-Multi", "2"), ("X-Multi", "3"), ("X-Other", "v"))
    )
  }
}
