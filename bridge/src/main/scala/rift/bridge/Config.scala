package rift.bridge

import java.net.{InetSocketAddress, URI}
import java.nio.file.{Files, Path}

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*
import scala.jdk.DurationConverters.*

import rift.model.{Port, Protocol}

import io.github.achirdlabs.rift.{ConnectOptions, EmbeddedOptions, SpawnOptions}
import io.github.achirdlabs.rift.HostResolver as JHostResolver
import io.github.achirdlabs.rift.VersionCheck as JVersionCheck
import io.github.achirdlabs.rift.UpstreamTrust as JUpstreamTrust
import io.github.achirdlabs.rift.{RecordMode as JRecordMode, RecordSpec as JRecordSpec}
import io.github.achirdlabs.rift.dsl.RequestField as JRequestField
import io.github.achirdlabs.rift.EventStreamOptions as JEventStreamOptions
import io.github.achirdlabs.rift.EventStreamOptions.EventType as JEventType

/** Mirrors rift-java's `VersionCheck` enum — how a mismatched engine/rift-java version is handled
  * on connect.
  */
enum VersionCheck:
  case Fail, Warn, Off

  private[bridge] def toJava: JVersionCheck = this match
    case VersionCheck.Fail => JVersionCheck.FAIL
    case VersionCheck.Warn => JVersionCheck.WARN
    case VersionCheck.Off => JVersionCheck.OFF

/** How the engine trusts an HTTPS origin a proxy stub dials (engine 0.18.0; rift-java 0.3.0 #225):
  * a private CA from a PEM file on the engine's host, an inline PEM, or no verification at all. The
  * engine applies it when its admin plane starts, and an imposter keeps the client it was created
  * with, so it is a transport setting rather than a per-imposter one.
  *
  * It applies to the embedded, spawn and container transports (`EmbeddedConfig`, `SpawnConfig`,
  * `ContainerConfig`); a connected engine is configured by whoever started it. In a container,
  * rift-java copies a [[CaFile]] or [[CaPem]] into the container when it starts and names it to the
  * engine (`RIFT_UPSTREAM_CA_FILE`); [[SkipVerify]] sets `RIFT_UPSTREAM_TLS_SKIP_VERIFY` (rift-java
  * 0.3.1 #248). A [[CaFile]] is read when the engine or container starts, so the bridge first
  * checks, when the config is turned into options, that its absolute path is a readable regular
  * file: one that is not fails with `RiftError.InvalidDefinition` naming that path, on every
  * transport and before any engine, process or container starts (#197). A file removed after that
  * check still fails the start itself.
  *
  * rift-java sends it only to an engine that supports it: the embedded transport checks the
  * engine's advertised `serveOptions` (an engine without it fails with
  * `RiftError.EngineUnavailable`), spawn checks the declared `version`, and the container checks
  * its image tag (a tag that is not a version, such as `latest`, cannot be checked). An inline PEM
  * without a certificate block, [[CaPem]] on spawn (the engine CLI has no inline form — write the
  * PEM to a file and use [[CaFile]]), and any trust on a spawn `version` or container image tag
  * older than 0.18.0 are refused before an engine starts: `RiftConnector.embedded`/`spawn`/
  * `container`, and every effect surface over them, fail with the typed
  * `RiftError.InvalidDefinition` (#193, #194).
  */
enum UpstreamTrust:
  case CaFile(pem: Path)
  case CaPem(pem: String)
  case SkipVerify

  private[bridge] def toJava: JUpstreamTrust = this match
    case UpstreamTrust.CaFile(pem) =>
      // rift-java reads the file only at start, and in a container outside its typed errors
      // (#197). Check the absolute path it resolves, so the message names the file it would read.
      val path = pem.toAbsolutePath
      if !(Files.isRegularFile(path) && Files.isReadable(path)) then
        throw IllegalArgumentException(s"upstreamTrust CaFile is not a readable file: $path")
      JUpstreamTrust.CaFile(path)
    case UpstreamTrust.CaPem(pem) => JUpstreamTrust.CaPem(pem)
    case UpstreamTrust.SkipVerify => JUpstreamTrust.SkipVerify()

/** Where the system under test reaches an imposter on a connected engine: the seam behind an
  * imposter handle's `uri` (rift-java 0.3.2's `HostResolver`, rift-java#251). Leave
  * `ConnectConfig.hostResolver` unset for the default, the admin host with the imposter's port and
  * the imposter's protocol as the scheme.
  *
  * The two cases differ in who owns the scheme, which only the resolver can know because it depends
  * on the path the traffic takes:
  *
  *   - [[ByProtocol]] — straight to the imposter's own listener, so the scheme follows the
  *     imposter's [[Protocol]]: an `https` imposter must come back as `https://`.
  *   - [[ByPort]] — through a hop that speaks its own scheme, such as the engine's `/__rift/<port>`
  *     gateway on the admin listener. The URI is used verbatim, scheme included, whatever the
  *     imposter's protocol.
  */
enum HostResolver:
  case ByProtocol(resolve: (Protocol, Int) => URI)
  case ByPort(resolve: Int => URI)

  private[bridge] def toJava: JHostResolver = this match
    case HostResolver.ByProtocol(f) =>
      (protocol, port) => f(HostResolver.protocolOf(protocol), port)
    case HostResolver.ByPort(f) => (_, port) => f(port)

object HostResolver:
  // rift-java hands over the imposter's engine protocol as a string. The engine refuses anything
  // but http/https on create (see `Protocol`), so another value is a broken invariant, not input.
  private def protocolOf(name: String): Protocol = name match
    case "http" => Protocol.Http
    case "https" => Protocol.Https
    case other => throw IllegalStateException(s"imposter reported an unknown protocol: $other")

/** Scala-idiomatic mirror of `ConnectOptions` — connecting to an already-running engine.
  *
  * `interceptAddress` is where this client reaches an intercept listener the engine starts, given
  * the engine-side port. Unset, the engine's reported bind address is used, with a wildcard bind
  * replaced by the admin host; set it when the engine's ports are remapped (`docker run -p`,
  * `kubectl port-forward`, an SSH tunnel). It is also asked about the requested port before the
  * listener starts, so throwing for a port it cannot reach refuses the start with nothing started.
  * It is not consulted for a listener attached at an explicit endpoint (`interceptAttach`).
  * `ContainerConfig` needs none: the container transport installs its own Docker mapping.
  */
final case class ConnectConfig(
    adminUri: URI,
    apiKey: Option[String] = None,
    requestTimeout: FiniteDuration = 30.seconds,
    versionCheck: VersionCheck = VersionCheck.Fail,
    hostResolver: Option[HostResolver] = None,
    interceptAddress: Option[Int => InetSocketAddress] = None
):
  private[bridge] def toOptions: ConnectOptions =
    val builder = ConnectOptions.builder(adminUri)
    apiKey.foreach(builder.apiKey)
    builder.requestTimeout(requestTimeout.toJava)
    builder.versionCheck(versionCheck.toJava)
    hostResolver.foreach(r => builder.hostResolver(r.toJava))
    interceptAddress.foreach(f => builder.interceptAddress(port => f(port)))
    builder.build()

/** Scala-idiomatic mirror of `EmbeddedOptions` — an in-process engine (requires the natives
  * classifier jar and `--enable-native-access` — see `RiftNatives`).
  */
final case class EmbeddedConfig(
    libraryPath: Option[Path] = None,
    adminHost: String = "127.0.0.1",
    adminPort: Int = 0,
    serveAdminEagerly: Boolean = false,
    apiKey: Option[String] = None,
    versionCheck: VersionCheck = VersionCheck.Fail,
    /** Outbound TLS trust for proxy stubs; see [[UpstreamTrust]]. Setting it makes rift-java serve
      * the embedded admin plane eagerly, since that is when the engine applies it.
      */
    upstreamTrust: Option[UpstreamTrust] = None
):
  private[bridge] def toOptions: EmbeddedOptions =
    val builder = EmbeddedOptions.builder()
    libraryPath.foreach(builder.libraryPath)
    builder.adminHost(adminHost)
    builder.adminPort(adminPort)
    builder.serveAdminEagerly(serveAdminEagerly)
    apiKey.foreach(builder.apiKey)
    builder.versionCheck(versionCheck.toJava)
    upstreamTrust.foreach(t => builder.upstreamTrust(t.toJava))
    builder.build()

/** Scala-idiomatic mirror of `SpawnOptions` — launching the engine binary as a child process. */
final case class SpawnConfig(
    binaryPath: Option[Path] = None,
    version: String = RiftVersions.engine,
    host: String = "127.0.0.1",
    adminPort: Int = 0,
    allowInjection: Boolean = true,
    localOnly: Boolean = true,
    logLevel: String = "info",
    env: Map[String, String] = Map.empty,
    workingDir: Option[Path] = None,
    mirrorUrl: Option[URI] = None,
    startupTimeout: FiniteDuration = 15.seconds,
    shutdownTimeout: FiniteDuration = 5.seconds,
    inheritLog: Boolean = false,
    /** Outbound TLS trust for proxy stubs; see [[UpstreamTrust]]. Needs a declared `version` of
      * 0.18.0 or later, and not [[UpstreamTrust.CaPem]].
      */
    upstreamTrust: Option[UpstreamTrust] = None
):
  private[bridge] def toOptions: SpawnOptions =
    val builder = SpawnOptions.builder()
    binaryPath.foreach(builder.binaryPath)
    builder.version(version)
    builder.host(host)
    builder.adminPort(adminPort)
    builder.allowInjection(allowInjection)
    builder.localOnly(localOnly)
    builder.logLevel(logLevel)
    if env.nonEmpty then builder.env(env.asJava)
    workingDir.foreach(builder.workingDir)
    mirrorUrl.foreach(builder.mirrorUrl)
    builder.startupTimeout(startupTimeout.toJava)
    builder.shutdownTimeout(shutdownTimeout.toJava)
    builder.inheritLog(inheritLog)
    upstreamTrust.foreach(t => builder.upstreamTrust(t.toJava))
    builder.build()

/** `RiftConnector.container` config. No `toOptions`: the testcontainers transport is configured
  * directly on `RiftContainer`, not through one of rift-java's `*Options` builders. rift-java's
  * refusals while it is configured surface as `RiftError.InvalidDefinition`, as for the other
  * transports' options.
  */
final case class ContainerConfig(
    image: Option[String] = None,
    imposterPorts: Vector[Int] = Vector.empty,
    apiKey: Option[String] = None,
    gateway: Boolean = false,
    interceptPort: Option[Int] = None,
    // Enable the engine's script-injection surface (`_rift.script`, `_behaviors.decorate`). The
    // engine gates it behind `--allowInjection` (env `MB_ALLOW_INJECTION`) and defaults it OFF for
    // safety, so this stays opt-in; a consumer that drives the scripting capability sets it true.
    allowInjection: Boolean = false,
    /** Outbound TLS trust for proxy stubs; see [[UpstreamTrust]]. Takes every variant, including
      * [[UpstreamTrust.CaPem]] (the transport writes the file into the container). Needs an image
      * of engine 0.18.0 or later: a version tag older than that is refused.
      */
    upstreamTrust: Option[UpstreamTrust] = None,
    /** A committed CA for the listener launched with `interceptPort`, so a SUT in its own container
      * can trust it before it starts. Needs `interceptPort`: the engine reads a CA only when it
      * launches a listener. `Pem` and `FromKeyStore` are sent as PEM text; `PemFiles` are read
      * **here**, in this JVM, and copied into the container (the engine's filesystem is the
      * container's). `CaMaterial.Generated` is refused: a launched listener cannot hand a key back.
      * The attached handle's `caMaterial` returns the pair.
      */
    interceptCa: Option[CaMaterial] = None,
    /** Exposes this port for an intercept listener started at runtime by `RiftConnector.intercept`
      * rather than at launch. Start it with `InterceptConfig(host = "0.0.0.0", port = <this
      * port>)`: Docker maps only exposed ports, and only to the container's own interfaces, not its
      * loopback. Exclusive with `interceptPort` — an engine runs one listener.
      */
    exposedInterceptPort: Option[Int] = None
)

/** Mirrors rift-java's `RecordMode` — how a proxy-capture session records matched requests. */
enum RecordMode:
  case Once, Always, Transparent

  private[bridge] def toJava: JRecordMode = this match
    case RecordMode.Once => JRecordMode.ONCE
    case RecordMode.Always => JRecordMode.ALWAYS
    case RecordMode.Transparent => JRecordMode.TRANSPARENT

/** Mirrors rift-java's `dsl.RequestField` — a request attribute a recording turns into a stub
  * predicate (`RecordSpec.generateBy`).
  */
enum RequestField:
  case Method, Path, Query, Headers, Body

  private[bridge] def toJava: JRequestField = this match
    case RequestField.Method => JRequestField.METHOD
    case RequestField.Path => JRequestField.PATH
    case RequestField.Query => JRequestField.QUERY
    case RequestField.Headers => JRequestField.HEADERS
    case RequestField.Body => JRequestField.BODY

/** Scala-idiomatic mirror of `RecordSpec` — configures a `startRecording` proxy-capture session.
  * The defaults mirror the facade builder's own defaults exactly (`RecordSpec.builder()`: `mode =
  * ONCE`, `generateBy = [METHOD, PATH]`, `addWaitBehavior = true`, `ignoreHeaders = []`), so
  * `RecordSpec()` behaves identically to the facade's no-spec `startRecording(origin)`.
  */
final case class RecordSpec(
    mode: RecordMode = RecordMode.Once,
    generateBy: Vector[RequestField] = Vector(RequestField.Method, RequestField.Path),
    addWaitBehavior: Boolean = true,
    ignoreHeaders: Vector[String] = Vector.empty
):
  private[bridge] def toJava: JRecordSpec =
    JRecordSpec
      .builder()
      .mode(mode.toJava)
      .generateBy(generateBy.map(_.toJava)*)
      .addWaitBehavior(addWaitBehavior)
      .ignoreHeaders(ignoreHeaders*)
      .build()

/** Mirrors rift-java's `EventStreamOptions.EventType` — which envelope categories the admin SSE
  * stream subscribes to (`RiftConnector.events`, issue #87).
  */
enum EventType:
  case Requests, Lifecycle

  private[bridge] def toJava: JEventType = this match
    case EventType.Requests => JEventType.REQUESTS
    case EventType.Lifecycle => JEventType.LIFECYCLE

/** Scala-idiomatic mirror of `EventStreamOptions` — configuring `RiftConnector.events` (DESIGN.md
  * §9 item 2, D3, issue #87). Empty/`None` fields mean "facade default": `toOptions` calls the
  * builder setter only when a field is set, so the facade's own defaults (notably the private
  * `DEFAULT_IDLE_TIMEOUT`) travel untouched rather than being re-encoded here. `filters` reuses
  * `TailFilter` through the same `FacadeEncode.matchClauses` seam the request tail's server-side
  * filtering already goes through (Facade.scala).
  */
final case class EventStreamConfig(
    types: Set[EventType] = Set.empty,
    port: Option[Port] = None,
    filters: Vector[TailFilter] = Vector.empty,
    idleTimeout: Option[FiniteDuration] = None
):
  private[bridge] def toOptions: JEventStreamOptions =
    val builder = JEventStreamOptions.builder()
    if types.nonEmpty then builder.types(types.toArray.map(_.toJava)*)
    port.foreach(p => builder.port(Port.value(p)))
    // `match` is a Scala 3 reserved word — the facade builder's method of that name needs backticks.
    if filters.nonEmpty then builder.`match`(FacadeEncode.matchClauses(filters)*)
    idleTimeout.foreach(d => builder.idleTimeout(d.toJava))
    builder.build()
