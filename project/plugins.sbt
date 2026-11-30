/* Formatting & linting. */
addSbtPlugin("org.scalameta" % "sbt-scalafmt" % "2.6.2")
addSbtPlugin("ch.epfl.scala" % "sbt-scalafix" % "0.14.10")

/* Documentation. */
addSbtPlugin("org.scalameta" % "sbt-mdoc" % "2.10.0")

/* Publishing & release. */
addSbtPlugin("com.github.sbt" % "sbt-dynver" % "5.2.0")

/* Signing for Maven Central (`publishSigned`). */
addSbtPlugin("com.github.sbt" % "sbt-pgp" % "2.4.0")
