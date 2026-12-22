# rift-scala

Official Scala 3 SDK for [Rift](https://github.com/achird-labs/rift) — a high-performance,
Mountebank-compatible HTTP/HTTPS mock server written in Rust. Effect-library-native:
ZIO, Cats Effect 3 / FS2, or no effect system at all.

📖 **Documentation site: [achird-labs.github.io/rift-scala](https://achird-labs.github.io/rift-scala/)**

> **Available on Maven Central.** The current release is **0.4.0** under the
> `io.github.achird-labs` group ID. It runs the engine four ways — embedded (in-process over
> Panama FFM, no Docker), connected to any running admin endpoint, as a managed spawned
> binary, or in a container — with the full feature surface on each.

## What it looks like

```scala
import zio.*
import zio.test.*

import rift.dsl.*
import rift.zio.Rift

object PaymentsSpec extends ZIOSpecDefault:

  def spec = suite("payments")(
    test("records the lookup"):
      for
        users <- Rift.create(
          imposter("users").record.stub(
            get("/api/users/1").reply(ok.json("""{"id":1}"""))
          )
        )
        _ <- callSut(users.uri) // point your SUT at users.uri
        _ <- users.verify(get("/api/users/1"), 1)
      yield assertCompletes
  ).provideShared(Rift.embedded)
```

`Rift.embedded` needs no Docker and no separate binary; swap it for `Rift.connect(uri)`,
`Rift.spawn()` or `Rift.container()` without touching the test body.

## Installation

Every module is published under `io.github.achird-labs` for Scala 3. Pick the surface that
matches your effect system:

```scala
// ZIO
libraryDependencies += "io.github.achird-labs" %% "rift-scala-zio" % "0.4.0" % Test

// Cats Effect 3
libraryDependencies += "io.github.achird-labs" %% "rift-scala-cats" % "0.4.0" % Test

// no effect system
libraryDependencies += "io.github.achird-labs" %% "rift-scala-pure" % "0.4.0" % Test
```

The **embedded** transport additionally needs the engine's native library and the JVM flag
`--enable-native-access=ALL-UNNAMED`:

```scala
libraryDependencies ++= Seq(
  "io.github.achird-labs" % "rift-java-embedded" % "0.3.10" % Test,
  ("io.github.achird-labs" % "rift-java-natives" % "0.3.10" % Test)
    .classifier(RiftNatives.currentClassifier)   // linux-x86_64, darwin-aarch64, …
)
```

`rift-java-embedded` is JDK-22 bytecode (stable FFM); on JDK 21 use `rift-java-embedded-jdk21`,
which also requires `--enable-preview`. The other transports have no such requirement — the
SDK itself targets **JDK 21+**.

## Modules

| Artifact | Contents |
|---|---|
| `rift-scala-model` | pure typed wire model + DSL (no effect dependency) |
| `rift-scala-bridge` | transports + natives via [rift-java](https://github.com/achird-labs/rift-java) |
| `rift-scala-zio` / `rift-scala-zio-testkit` | ZIO service + ZLayer lifecycles, `ZStream` request tail, zio-test glue |
| `rift-scala-cats` / `rift-scala-cats-testkit` | Cats Effect 3 `Rift[F]`, `Resource` lifecycles, munit/weaver glue |
| `rift-scala-fs2` | `Stream[F, RecordedRequest]` tailing + verification pipes |
| `rift-scala-kyo` | reserved for a Kyo surface; not implemented yet, so the artifact is empty (#11) |
| `rift-scala-pure` | `Either`-based sync surface, `Using`-friendly |
| `rift-scala-zio-json` / `rift-scala-circe` | `JsonBody[A]` codec side-cars (typed request/response bodies) |
| `rift-scala-zio-bdd` | [zio-bdd](https://github.com/EtaCassiopeia/zio-bdd) `MockControl` adapter backed by rift-scala |

One DSL, every effect system above — full feature surface on each, including stateful scenarios,
fault injection, spaces/flow-state with declarative state writes, behaviors on every response type,
proxy record/replay, HTTPS client-certificate auth, declarative conditional GET and TLS-MITM intercept
(with atomic `replaceRules` and cross-host `forward`). Proxy stubs can reach an
HTTPS origin behind a private CA via `upstreamTrust` on the embedded, spawn and container configs.

### Testing a client you cannot configure

Handing a test's own HTTP client `handle.sslContext` covers the easy case. The hard one is a
system under test that builds its client deep inside a vendor SDK, where the only reachable seam
is process-global. `rift-scala-zio-testkit` wires those seams and puts them back afterwards:

| Tier | The SUT's client reads | Fixture |
|---|---|---|
| 1. injectable | whatever you pass its builder | `handle.sslContext` / `handle.proxySelector` — no fixture needed |
| 2. runtime defaults | `SSLContext.getDefault`, `ProxySelector.getDefault` (a stock `java.net.http.HttpClient` does) | `intercept.systemSslContext`, `intercept.systemProxySelector` |
| 3. boot-time properties | `javax.net.ssl.trustStore` once at first TLS init, `https.proxyHost` (Apache HttpClient, and most SDKs on it) | `intercept.systemProxyProps` + the `sbt-rift` plugin |

```scala
import rift.dsl.*
import rift.zio.InterceptHandle
import rift.zio.testkit.{InterceptTestConfig, intercept}
import rift.zio.testkit.aspects as riftAspects   // `ZIOSpec` already has an `aspects` member

object DatafileFaultSpec extends ZIOSpecDefault:
  def spec = suite("datafile fetch")(
    test("a rejected key degrades instead of failing") {
      for
        handle <- ZIO.service[InterceptHandle]
        _      <- handle.clearRules
        _      <- handle.rule().serve(status(401))
        …
      yield assertCompletes
    }
  ).provideShared(
    intercept.tlsIntercept(InterceptTestConfig(proxySelector = true, sslContext = true))
  ) @@ TestAspect.sequential @@ riftAspects.embeddedOnly
```

`tlsIntercept` installs only what you ask for, restores it when the scope closes — including on
failure and interruption — and `embeddedOnly` marks the suite *ignored*, not failed, on a JVM that
cannot load the embedded engine. Because the state it touches is process-wide, such a suite must be
`sequential`. It runs an embedded engine by default; pass
`InterceptEngine.container(ContainerConfig(interceptPort = Some(4700)))` as its second argument to
run the proxy in a `rift-proxy` container instead, launched with the build's (or an explicit) CA.
A listener launched that way cannot hand a key back, so a `Generated` CA there is the engine's
own ephemeral one; use `exposedInterceptPort` and start the listener at runtime when you need it.

An intercept with no CA configured mints an ephemeral one and keeps its key; ask for
`CaMaterial.Generated` when you need `caMaterial` to hand the key back (engine >= 0.13.4).

Tier 3 additionally needs a CA in a truststore on disk *before* the JVM forks, which no library can
arrange from inside that JVM. The `sbt-rift` plugin generates one and points the fork at it:

```scala
// project/plugins.sbt
addSbtPlugin("io.github.achird-labs" % "sbt-rift" % "0.4.0")

// build.sbt
lazy val myTests = (project in file("my-tests")).enablePlugins(RiftTlsPlugin)
```

That sets `rift.ca.p12`, which `intercept.caFromBuildProps` reads back — so the proxy mints its leaf
certificates from the very CA the forked JVM already trusts. The CA is a throwaway generated per
checkout under `target/`; nothing secret is written or committed.

### zio-bdd conformance

`rift-scala-zio-bdd` is certified against zio-bdd's **own published conformance catalogue**
(`zio-bdd-mock-conformance`), the compliance bar zio-bdd defines for third-party `MockControl`
adapters — not a hand-written stand-in. It passes every scenario its capabilities cover, and the
suite runs in CI on every commit.

## Documentation

- [Design](docs/DESIGN.md) — the accepted API design (RFC-003), module graph, and rationale
- [Parity](docs/PARITY.md) — feature parity against the engine surface
- [Ledger pattern](docs/samples/ledger-pattern.md) — a runnable end-to-end walkthrough
  (intercept + datafile hot-swap + async polling), mirrored by a real spec in the test suite

## Building

Scala 3, sbt multi-module. Requires JDK 21+ (CI builds on JDK 21 and 22).

```sh
sbt compile          # compile every module
sbt test             # run all tests
sbt scalafmtCheckAll # verify formatting (scalafmtAll to fix)
```

Module dependency graph: `model ◁ bridge ◁ {zio, cats, kyo, pure}`, `zio ◁ zio-testkit ◁ zio-bdd`,
`cats ◁ {cats-testkit, fs2}`, plus the model-only codec side-cars `zio-json` and `circe` (full
picture in [docs/DESIGN.md](docs/DESIGN.md) §3).

The engine version is pinned transitively by `rift-java` — never pin it separately. `scripts/bump.sh`
moves that pin and every version literal that tracks it; a daily workflow opens the bump PR
automatically. Releases publish to Maven Central via `sbt-ci-release` on a `v*` tag.
