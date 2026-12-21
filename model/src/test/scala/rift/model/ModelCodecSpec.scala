package rift.model

import rift.json.Json

class ModelCodecSpec extends munit.FunSuite:

  private def parse(s: String): Json = Json.parse(s).fold(e => fail(e.toString), identity)
  private def decode(s: String): ImposterDefinition =
    ImposterDefinition.fromJson(parse(s)).fold(e => fail(e.toString), identity)

  // ── AC5: explicit ports respected verbatim ────────────────────────────────
  test("an explicit port survives decode -> encode verbatim"):
    val d = decode("""{"port":4545,"protocol":"http"}""")
    assertEquals(d.port.map(Port.value), Some(4545))
    assertEquals(d.toJson.get("port"), Some(Json.Num(BigDecimal(4545))))

  test("an absent port stays absent on the wire (engine assigns)"):
    val d = decode("""{"protocol":"http"}""")
    assertEquals(d.port, None)
    assertEquals(d.toJson.get("port"), None)

  test("Port rejects out-of-range values and accepts the boundaries"):
    assert(Port.from(0).isLeft)
    assert(Port.from(65536).isLeft)
    assert(Port.from(-1).isLeft)
    assertEquals(Port.from(1).map(Port.value), Right(1))
    assertEquals(Port.from(65535).map(Port.value), Right(65535))

  test("decoding an out-of-range port is an error, not a silent clamp"):
    assert(ImposterDefinition.fromJson(parse("""{"port":99999}""")).isLeft)

  // #216: engine 0.22.0 removed the Redis flow-state backend. An imposter exported from an older
  // engine (or Mountebank-era fixture) that still names it must keep decoding — the block rides on
  // `FlowStateConfig.extra` and is written back as it was read.
  test("an imposter whose _rift.flowState names the removed redis backend still decodes"):
    val src =
      """{"port":4545,"protocol":"http","_rift":{"flowState":{"backend":"redis","ttlSeconds":30,"redis":{"url":"redis://h:6379","poolSize":5}}}}"""
    val d = decode(src)
    val flowState = d.rift.flatMap(_.flowState).getOrElse(fail("flowState was dropped"))
    assertEquals(flowState.ttlSeconds, Some(30L))
    assertEquals(
      d.toJson.get("_rift", "flowState", "redis").map(_.render),
      Some("""{"url":"redis://h:6379","poolSize":5}""")
    )
    assertEquals(d.toJson.get("_rift", "flowState", "backend"), Some(Json.Str("redis")))

  // ── AC2: unknown keys survive via `extra` ─────────────────────────────────
  test("unknown imposter keys are preserved through a round-trip"):
    val src = """{"protocol":"http","futureKnob":{"a":[1]},"anotherOne":true}"""
    val d = decode(src)
    assertEquals(d.extra.map(_._1).toSet, Set("futureKnob", "anotherOne"))
    assert(d.toJson.semanticEquals(parse(src)), "unknown keys must survive re-encoding")

  test("unknown stub and response keys are preserved"):
    val src =
      """{"protocol":"http","stubs":[{"predicates":[],"responses":[{"is":{"statusCode":200},
        |"futureResponseKey":1}],"futureStubKey":"x"}]}""".stripMargin.replace("\n", "")
    assert(decode(src).toJson.semanticEquals(parse(src)))

  test("a modeled key appearing in `extra` is a construction error"):
    // `port` is modeled, so it must never be smuggled through `extra` (rift-java 0.1.1 policy)
    val bad = ImposterDefinition(extra = Vector("port" -> Json.Num(BigDecimal(1))))
    intercept[IllegalArgumentException](bad.toJson)

  test("`extra` rejects duplicate keys"):
    intercept[IllegalArgumentException]:
      ImposterDefinition(extra = Vector("a" -> Json.Null, "a" -> Json.Null)).toJson

  // ── wire-shape fidelity ───────────────────────────────────────────────────
  test("allowCORS keeps its exact wire casing"):
    val d = decode("""{"protocol":"http","allowCORS":true}""")
    assertEquals(d.allowCors, true)
    assertEquals(d.toJson.get("allowCORS"), Some(Json.Bool(true)))

  // #219 — since rift#1453 the engine accepts any JSON value for allowCORS and enables it by
  // JavaScript truthiness (Mountebank 2.9.2+), printing it verbatim in every imposter view. Decoding
  // such a view must never fail. The table below is JS's falsy set (false, null, 0, -0, "") against
  // a sample of truthy values that look falsy; rift-java 0.3.9 decodes this exact table the same.
  private val allowCorsTruthiness: Vector[(String, Boolean)] = Vector(
    "true" -> true,
    "false" -> false,
    "null" -> false,
    "0" -> false,
    "-0" -> false,
    "0.0" -> false,
    "\"\"" -> false,
    "1" -> true,
    "-1.5" -> true,
    "\"yes\"" -> true,
    "\"false\"" -> true,
    "\"0\"" -> true,
    "[]" -> true,
    "{}" -> true,
    """{"origin":"*"}""" -> true
  )

  test("a non-boolean allowCORS decodes by JavaScript truthiness, never failing"):
    for (raw, enabled) <- allowCorsTruthiness do
      val d = decode(s"""{"protocol":"http","allowCORS":$raw}""")
      assertEquals(d.allowCors, enabled, s"allowCORS: $raw")

  test("a decoded allowCORS re-encodes as true when truthy and is omitted when falsy"):
    for (raw, enabled) <- allowCorsTruthiness do
      val encoded = decode(s"""{"protocol":"http","allowCORS":$raw}""").toJson.get("allowCORS")
      assertEquals(encoded, Option.when(enabled)(Json.Bool(true)), s"allowCORS: $raw")

  test("a non-boolean allowCORS never lands on extra"):
    val d = decode("""{"protocol":"http","allowCORS":"yes"}""")
    assertEquals(d.extra, Vector.empty)

  test("default-valued fields are omitted from the wire"):
    val encoded = ImposterDefinition().toJson
    assertEquals(encoded.get("recordRequests"), None)
    assertEquals(encoded.get("allowCORS"), None)
    assertEquals(encoded.get("stubs"), None)

  test("a bare scenarioName decodes without state transitions"):
    // the fixtures use scenarioName purely as a label
    val d = decode("""{"protocol":"http","stubs":[{"scenarioName":"S","predicates":[],
      |"responses":[{"is":{"statusCode":200}}]}]}""".stripMargin.replace("\n", ""))
    assertEquals(d.stubs.head.scenario, Some(ScenarioRef("S", None, None)))

  test("the full scenario triplet round-trips"):
    val src = """{"protocol":"http","stubs":[{"scenarioName":"checkout",
      |"requiredScenarioState":"Started","newScenarioState":"paid","predicates":[],
      |"responses":[{"is":{"statusCode":200}}]}]}""".stripMargin.replace("\n", "")
    val d = decode(src)
    assertEquals(
      d.stubs.head.scenario,
      Some(ScenarioRef("checkout", Some("Started"), Some("paid")))
    )
    assert(d.toJson.semanticEquals(parse(src)))

  test("custom HTTP methods survive as Method.Custom"):
    val src =
      """{"predicates":[{"equals":{"method":"PURGE"}}],"responses":[{"is":{"statusCode":200}}]}"""
    val stub = Stub.fromJson(parse(src)).fold(e => fail(e.toString), identity)
    assert(stub.toJson.semanticEquals(parse(src)))

  test("predicate params sit alongside the operator key, not inside it"):
    // { "jsonpath": {...}, "exists": {...} } — the shape used by task-management-api.json
    val src = """{"jsonpath":{"selector":"$.name"},"exists":{"body":true}}"""
    val p = Predicate.fromJson(parse(src)).fold(e => fail(e.toString), identity)
    assertEquals(p.params.selector, Some(PredicateSelector.JsonPath("$.name")))
    assert(p.toJson.semanticEquals(parse(src)))

  // ── #211: keyCaseSensitive is a predicate parameter, not an operator ──────
  private def predicate(src: String): Predicate =
    Predicate.fromJson(parse(src)).fold(e => fail(e.toString), identity)

  test("keyCaseSensitive true decodes as a parameter beside the operator (#211)"):
    val src = """{"keyCaseSensitive":true,"equals":{"headers":{"X-A":"1"}}}"""
    val p = predicate(src)
    assertEquals(p.params.keyCaseSensitive, Some(true))
    assertEquals(p.op, PredicateOp.Equals(Fields(Vector("headers" -> parse("""{"X-A":"1"}""")))))
    assertEquals(p.toJson.get("keyCaseSensitive"), Some(Json.Bool(true)))
    assert(p.toJson.semanticEquals(parse(src)))

  test("an explicit keyCaseSensitive false survives the round trip (#211)"):
    val src = """{"caseSensitive":true,"keyCaseSensitive":false,"equals":{"query":{"q":"A"}}}"""
    val p = predicate(src)
    assertEquals(p.params.keyCaseSensitive, Some(false))
    assertEquals(p.params.caseSensitive, true)
    assertEquals(p.toJson.get("keyCaseSensitive"), Some(Json.Bool(false)))
    assert(p.toJson.semanticEquals(parse(src)))

  test("an absent keyCaseSensitive stays absent so the engine inherits caseSensitive (#211)"):
    val p = predicate("""{"caseSensitive":true,"equals":{"headers":{"X-A":"1"}}}""")
    assertEquals(p.params.keyCaseSensitive, None)
    assertEquals(p.toJson.get("keyCaseSensitive"), None)

  test("a non-boolean keyCaseSensitive is a decode error naming the key (#211)"):
    val result = Predicate.fromJson(parse("""{"keyCaseSensitive":"yes","exists":{"body":true}}"""))
    assertEquals(result.left.map(_.path), Left(Vector("keyCaseSensitive")))

  test("keyCaseSensitive inside a nested and/not predicate decodes (#211)"):
    val src =
      """{"and":[{"not":{"keyCaseSensitive":true,"exists":{"headers":{"X-B":true}}}}]}"""
    val p = predicate(src)
    p.op match
      case PredicateOp.And(Vector(Predicate(PredicateOp.Not(inner), _))) =>
        assertEquals(inner.params.keyCaseSensitive, Some(true))
      case other => fail(s"expected and[not], got $other")
    assert(p.toJson.semanticEquals(parse(src)))

  test("an imposter whose stub sets keyCaseSensitive reads back (#211)"):
    val src =
      """{"protocol":"http","stubs":[{"predicates":[{"keyCaseSensitive":true,
        |"equals":{"headers":{"X-A":"1"}}}],"responses":[{"is":{"statusCode":200}}]}]}""".stripMargin
        .replace("\n", "")
    val d = decode(src)
    assertEquals(d.stubs.head.predicates.head.params.keyCaseSensitive, Some(true))
    assert(d.toJson.semanticEquals(parse(src)))

  test("_behaviors wait round-trips as both a fixed number and an inject"):
    val fixed = """{"is":{"statusCode":200},"_behaviors":{"wait":100}}"""
    val inject =
      """{"is":{"statusCode":200},"_behaviors":{"wait":{"inject":"function(){return 1;}"}}}"""
    List(fixed, inject).foreach: src =>
      val r = Response.fromJson(parse(src)).fold(e => fail(e.toString), identity)
      assert(r.toJson.semanticEquals(parse(src)), s"did not round-trip: $src")

  test("an unknown behavior key survives as Behaviors.Unknown"):
    val src = """{"is":{"statusCode":200},"_behaviors":{"someFutureBehavior":{"x":1}}}"""
    val r = Response.fromJson(parse(src)).fold(e => fail(e.toString), identity)
    assert(r.toJson.semanticEquals(parse(src)))

  test("decode errors identify the offending path rather than throwing"):
    val e = ImposterDefinition.fromJson(parse("""{"protocol":"gopher"}""")).left.toOption.get
    assert(e.toString.contains("protocol"), s"error should mention the field, got: $e")

  // Issue #153 validates header names in the *DSL*, where a caller authors one. Decode is the
  // wire-fidelity layer and must stay permissive: a recorded fixture or an engine payload can
  // legitimately carry a name the DSL would refuse, and reproducing it is the whole contract.
  // Tightening decode to match the DSL would make such a fixture undecodable.
  test("decode stays permissive about header names the DSL would reject"):
    val src = """{"is":{"statusCode":200,"headers":{" Content-Type":"text/plain"}}}"""
    val r = Response.fromJson(parse(src)).fold(e => fail(e.toString), identity)
    assertEquals(
      r.asInstanceOf[Response.Is].response.headers.entries,
      Vector(" Content-Type" -> "text/plain")
    )
    assert(r.toJson.semanticEquals(parse(src)))
