package net.ghoula.eru.http

import java.net.InetAddress

/** Validation for bracketed IPv6 literals.
  *
  * Only syntax is checked: [[java.net.InetAddress.ofLiteral]] parses a literal and performs no DNS
  * lookup. A value must be wrapped in brackets and contain at least one colon.
  */
private[http] object IpLiteral {

  /** True when `value` is a bracketed IPv6 literal such as `[::1]`. */
  def isBracketedIpv6(value: String): Boolean = {
    if value.length < 3 || !value.startsWith("[") || !value.endsWith("]") then false
    else {
      val inner = value.substring(1, value.length - 1)
      inner.contains(':') && {
        try {
          InetAddress.ofLiteral(inner)
          true
        } catch {
          case _: IllegalArgumentException => false
        }
      }
    }
  }
}
