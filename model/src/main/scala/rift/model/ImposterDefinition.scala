package rift.model

import rift.json.{Json, JsonError}
import rift.json.JsonError.under
import JsonSupport.*

final case class ImposterDefinition(
    port: Option[Port] = None,
    /** Bind interface. The engine defaults to `0.0.0.0`; this pins a specific one. */
    host: Option[String] = None,
    protocol: Protocol = Protocol.Http,
    name: Option[String] = None,
    serviceName: Option[String] = None,
    /** Service-identity metadata, stored by the engine verbatim — hence raw `Json`. */
    serviceInfo: Option[Json] = None,
    recordRequests: Boolean = false,
    recordMatches: Boolean = false,
    /** rift#818 (engine 0.16.0): persisted config, not runtime ephemera. The engine defaults to
      * enabled and serializes the key only when false, so documents written before the field
      * existed stay byte-identical.
      */
    enabled: Boolean = true,
    stubs: Vector[Stub] = Vector.empty,
    defaultResponse: Option[IsResponse] = None,
    defaultForward: Option[String] = None,
    /** Written as `"allowCORS": true` when set. Read from any JSON value by JavaScript truthiness,
      * since the engine accepts and echoes any value (rift#1453); a non-boolean one is therefore
      * written back as `true`, or omitted when it was falsy.
      */
    allowCors: Boolean = false,
    strictBehaviors: Boolean = false,
    tls: Option[TlsMaterial] = None,
    /** HTTPS client-certificate settings (engine 0.18.0); see [[ClientAuth]]. */
    clientAuth: ClientAuth = ClientAuth.none,
    rift: Option[RiftConfig] = None,
    extra: Vector[(String, Json)] = Vector.empty
):
  def toJson: Json =
    val fixed: Vector[Option[(String, Json)]] = Vector(
      port.map(p => "port" -> Json.Num(BigDecimal(Port.value(p)))),
      host.map(h => "host" -> Json.Str(h)),
      Some("protocol" -> protocol.toJson),
      name.map(n => "name" -> Json.Str(n)),
      serviceName.map(n => "serviceName" -> Json.Str(n)),
      serviceInfo.map(i => "serviceInfo" -> i),
      if recordRequests then Some("recordRequests" -> Json.Bool(true)) else None,
      if recordMatches then Some("recordMatches" -> Json.Bool(true)) else None,
      // Inverted against its siblings on purpose: the engine's default is true, so `false` is the
      // non-default worth writing.
      if enabled then None else Some("enabled" -> Json.Bool(false)),
      if stubs.nonEmpty then Some("stubs" -> Json.Arr(stubs.map(_.toJson))) else None,
      defaultResponse.map(r => "defaultResponse" -> r.toJson),
      defaultForward.map(f => "defaultForward" -> Json.Str(f)),
      if allowCors then Some("allowCORS" -> Json.Bool(true)) else None,
      if strictBehaviors then Some("strictBehaviors" -> Json.Bool(true)) else None,
      rift.map(r => "_rift" -> r.toJson)
    )
    // types.rs:812-817 / ImposterDefinition.java:37-38,141-142 — no "tls" wrapper on the wire:
    // `cert`/`key` are flat top-level fields on the imposter object.
    val tlsFields: Vector[(String, Json)] =
      tls.toVector.flatMap(_.toJson.asObject.getOrElse(Vector.empty))
    buildObj(ImposterDefinition.modeledKeys, fixed.flatten ++ tlsFields ++ clientAuth.fields, extra)

object ImposterDefinition:
  private[rift] val modeledKeys = Set(
    "port",
    "host",
    "protocol",
    "name",
    "serviceName",
    "serviceInfo",
    "recordRequests",
    "recordMatches",
    "enabled",
    "stubs",
    "defaultResponse",
    "defaultForward",
    "allowCORS",
    "strictBehaviors",
    "cert",
    "key",
    "_rift"
  ) ++ ClientAuth.keys

  def fromJson(json: Json): Either[JsonError.Decode, ImposterDefinition] =
    for
      fields <- asObj(json, "imposter")
      port <- fields.field("port") match
        case None => Right(None)
        case Some(Json.Num(n)) if n.isValidInt =>
          Port
            .from(n.toInt)
            .map(Some(_))
            .left
            .map(msg => JsonError.Decode(msg, Vector.empty).under("port"))
        case Some(_) =>
          Left(JsonError.Decode("expected an integer port", Vector.empty).under("port"))
      protocol <- fields.field("protocol") match
        case Some(p) => Protocol.fromJson(p).left.map(_.under("protocol"))
        case None => Right(Protocol.Http)
      host <- optString(fields, "host")
      name <- optString(fields, "name")
      serviceName <- optString(fields, "serviceName")
      serviceInfo = fields.field("serviceInfo")
      recordRequests <- optBool(fields, "recordRequests", false)
      recordMatches <- optBool(fields, "recordMatches", false)
      enabled <- optBool(fields, "enabled", true)
      stubs <- fields.field("stubs") match
        case Some(s) => decodeArray(s, Stub.fromJson).left.map(_.under("stubs"))
        case None => Right(Vector.empty)
      defaultResponse <- fields.field("defaultResponse") match
        case Some(r) => IsResponse.fromJson(r).map(Some(_)).left.map(_.under("defaultResponse"))
        case None => Right(None)
      defaultForward <- optString(fields, "defaultForward")
      // Any JSON value, enabled by JavaScript truthiness (rift#1453, Mountebank 2.9.2+); #219.
      allowCors = fields.field("allowCORS").exists(jsTruthy)
      strictBehaviors <- optBool(fields, "strictBehaviors", false)
      // cert/key are flat on the wire — see the note on `toJson` above — so TlsMaterial is decoded
      // directly from the imposter's own fields, not from a nested "tls" object.
      tls <- (fields.field("cert"), fields.field("key")) match
        case (None, None) => Right(None)
        case _ => TlsMaterial.fromJson(json).map(Some(_)).left.map(_.under("cert/key"))
      clientAuth <- ClientAuth.fromFields(fields)
      rift <- fields.field("_rift") match
        case Some(r) => RiftConfig.fromJson(r).map(Some(_)).left.map(_.under("_rift"))
        case None => Right(None)
    yield ImposterDefinition(
      port = port,
      host = host,
      protocol = protocol,
      name = name,
      serviceName = serviceName,
      serviceInfo = serviceInfo,
      recordRequests = recordRequests,
      recordMatches = recordMatches,
      enabled = enabled,
      stubs = stubs,
      defaultResponse = defaultResponse,
      defaultForward = defaultForward,
      allowCors = allowCors,
      strictBehaviors = strictBehaviors,
      tls = tls,
      clientAuth = clientAuth,
      rift = rift,
      extra = fields.remainder(modeledKeys)
    )
