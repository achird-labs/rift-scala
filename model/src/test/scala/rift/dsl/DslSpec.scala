package rift.dsl

import rift.json.Json
import rift.model.*
import rift.model.Method.*
import scala.annotation.nowarn
import scala.concurrent.duration.*

class DslSpec extends munit.FunSuite:

  private def parse(s: String): Json = Json.parse(s).fold(e => fail(e.toString), identity)

  // ── AC7: request matching grammar ─────────────────────────────────────────
  test("on(method, path) builds an equals predicate over method and path"):
    val stub = on(GET, "/api/users/1").reply(ok).build
    assert(
      stub.toJson.semanticEquals(
        parse(
          """{"predicates":[{"equals":{"method":"GET","path":"/api/users/1"}}],
        |"responses":[{"is":{"statusCode":200}}]}""".stripMargin.replace("\n", "")
        )
      )
    )

  test("per-method shorthands agree with on(...)"):
    assertEquals(get("/health").reply(ok).build, on(GET, "/health").reply(ok).build)
    assertEquals(post("/api/users").reply(ok).build, on(POST, "/api/users").reply(ok).build)

  test("onRequest matches anything until refined"):
    assertEquals(onRequest.reply(ok).build.predicates, Vector.empty)

  test("field selectors and operators build the documented predicates"):
    val stub = on(GET, "/x")
      .where(header("Accept").contains("json"))
      .where(query("page").is("2"))
      .where(path.matches("""/api/users/\d+"""))
      .where(body.jsonPath("$.user.role").is("admin"))
      .reply(ok)
      .build
    val ops = stub.predicates.map(_.op.getClass.getSimpleName.stripSuffix("$"))
    // the leading Equals is on(GET, "/x") — `.where` refines it, it is never replaced
    assertEquals(ops, Vector("Equals", "Contains", "Equals", "Matches", "Equals"))
    assertEquals(
      stub.predicates.last.params.selector,
      Some(PredicateSelector.JsonPath("$.user.role"))
    )

  test("`.where` refines on(method, path) rather than replacing it"):
    // Regression: dropping the on(...) predicate once a `.where` appeared silently widened the stub
    // to every method and path — the opposite of what the expression says.
    val stub = on(GET, "/api/users/1").where(header("Accept").contains("json")).reply(ok).build
    assertEquals(stub.predicates.size, 2)
    assertEquals(
      stub.predicates.head.op,
      PredicateOp.Equals(
        Fields(Vector("method" -> Json.Str("GET"), "path" -> Json.Str("/api/users/1")))
      )
    )

  test("a refined stub still constrains method and path"):
    import rift.model.matching.{MatchResult, RequestMatcher}
    val m = on(GET, "/api/users/1").where(header("Accept").contains("json"))
    val wrongPath = RecordedRequest(
      method = GET,
      path = "/totally/other",
      query = Map.empty,
      headers = Headers(Map("Accept" -> "application/json")),
      body = None,
      bodyText = None,
      timestamp = java.time.Instant.EPOCH,
      requestFrom = None,
      flowId = None,
      pathParams = Map.empty,
      raw = Json.Null
    )
    assertNotEquals(RequestMatcher.evaluate(m, wrongPath), MatchResult.Matched)
    assertNotEquals(RequestMatcher.evaluate(m, wrongPath.copy(method = POST)), MatchResult.Matched)

  test("not / allOf / anyOf nest arbitrarily"):
    val stub = on(GET, "/x")
      .where(not(header("X-Debug").exists))
      .where(anyOf(query("v").is("1"), query("v").is("2")))
      .where(allOf(header("A").exists, not(anyOf(header("B").exists))))
      .reply(ok)
      .build
    // predicates(0) is on(GET, "/x"); the `.where` clauses follow in order
    stub.predicates(1).op match
      case PredicateOp.Not(inner) => assert(inner.op.isInstanceOf[PredicateOp.Exists])
      case other => fail(s"expected Not, got $other")
    stub.predicates(2).op match
      case PredicateOp.Or(ps) => assertEquals(ps.size, 2)
      case other => fail(s"expected Or, got $other")
    stub.predicates(3).op match
      case PredicateOp.And(ps) => assertEquals(ps.size, 2)
      case other => fail(s"expected And, got $other")

  test("caseSensitive and except set predicate params"):
    val stub = on(GET, "/x").where(body.is("A")).caseSensitive.except("""\d+""").reply(ok).build
    assertEquals(stub.predicates.head.params.caseSensitive, true)
    assertEquals(stub.predicates.head.params.except, Some("""\d+"""))

  test("keyCaseSensitive(false) emits an explicit false on every predicate (#211)"):
    val stub = on(GET, "/k").where(body.is("A")).keyCaseSensitive(false).reply(ok).build
    assertEquals(stub.predicates.map(_.params.keyCaseSensitive), Vector(Some(false), Some(false)))
    assert(
      stub.toJson.semanticEquals(
        parse(
          """{"predicates":[{"equals":{"method":"GET","path":"/k"},"keyCaseSensitive":false},
          |{"equals":{"body":"A"},"keyCaseSensitive":false}],
          |"responses":[{"is":{"statusCode":200}}]}""".stripMargin.replace("\n", "")
        )
      ),
      stub.toJson.render
    )

  test("keyCaseSensitive is independent of caseSensitive (#211)"):
    val stub = onRequest.where(path.is("/k")).caseSensitive.keyCaseSensitive(false).reply(ok).build
    val params = stub.predicates.head.params
    assertEquals((params.caseSensitive, params.keyCaseSensitive), (true, Some(false)))

  test("a stub that never calls keyCaseSensitive emits no keyCaseSensitive key (#211)"):
    val stub = on(GET, "/k").caseSensitive.reply(ok).build
    assertEquals(stub.toJson.render.contains("keyCaseSensitive"), false)

  test("caseSensitive(false) forces an explicit `false` onto the wire (#57)"):
    val stub = onRequest.where(path.is("/case")).caseSensitive(false).reply(ok).build
    val params = stub.predicates.head.params
    assertEquals(params.caseSensitive, false)
    assertEquals(params.caseSensitiveExplicit, true)
    assert(
      stub.toJson.semanticEquals(
        parse(
          """{"predicates":[{"equals":{"path":"/case"},"caseSensitive":false}],
          |"responses":[{"is":{"statusCode":200}}]}""".stripMargin.replace("\n", "")
        )
      )
    )

  // ── AC7: responses ────────────────────────────────────────────────────────
  test("status helpers carry the documented codes"):
    assertEquals(statusOf(ok), 200)
    assertEquals(statusOf(created), 201)
    assertEquals(statusOf(accepted), 202)
    assertEquals(statusOf(noContent), 204)
    assertEquals(statusOf(badRequest), 400)
    assertEquals(statusOf(notFound), 404)
    assertEquals(statusOf(status(503)), 503)

  // statusCode is Option on the wire (an is-response may omit it); a status *helper* must always
  // set one explicitly, so unwrapping here is part of the assertion.
  private def statusOf(r: ResponseBuilder): Int = r.build match
    case Response.Is(is, _, _, _) =>
      is.statusCode.getOrElse(fail("a status helper must set an explicit statusCode"))
    case other => fail(s"expected an is-response, got $other")

  test("ok.json validates a raw JSON string at build time"):
    assert(ok.json("""{"id":1}""").build.isInstanceOf[Response])
    intercept[IllegalArgumentException](ok.json("{not json"))

  test("ok.json(a) uses the JsonBody instance"):
    given JsonBody[Int] with
      def encode(a: Int): Json = Json.Num(BigDecimal(a))
      def decode(j: Json): Either[String, Int] = j match
        case Json.Num(v) => Right(v.toInt)
        case _ => Left("not a number")
    assertEquals(
      ok.json(7).build.asInstanceOf[Response.Is].response.body,
      Some(Json.Num(BigDecimal(7)))
    )

  test("headers and templating land on the wire"):
    val r = status(503).header("Retry-After", "30").json("""{"error":"x"}""").templated.build
    val is = r.asInstanceOf[Response.Is]
    assertEquals(is.response.headers.get("Retry-After"), Some("30"))
    assertEquals(is.rift.map(_.templated), Some(true))

  test("behaviors build the Mountebank _behaviors block"):
    val r = ok.after(150.millis).build.asInstanceOf[Response.Is]
    assert(r.toJson.get("_behaviors", "wait").contains(Json.Num(BigDecimal(150))))
    assert(ok.repeat(2).build.toJson.get("_behaviors", "repeat").contains(Json.Num(BigDecimal(2))))

  // Issue #159 — the DSL still writes the `_behaviors` object in the order it always did (wait,
  // decorate, copy, lookup, shellTransform, repeat), whatever order the chainers were called in,
  // and repeated chainers accumulate into one entry rather than repeating the key.
  test("the DSL writes the same _behaviors object whatever order the chainers run in"):
    val sel = rift.dsl.path
    val built = ok
      .repeat(2)
      .shellTransform("a")
      .copy(sel, "${x}", regex(".+"))
      .decorate("f")
      .after(5.millis)
      .copy(sel, "${y}", regex(".+"))
      .shellTransform("b")
      .build
    val copyEntry = (into: String) =>
      s"""{"from":"path","into":"$into","using":{"method":"regex","selector":".+"}}"""
    assertEquals(
      built.toJson.get("_behaviors").map(_.render),
      Some(
        s"""{"wait":5,"decorate":"f","copy":[${copyEntry("${x}")},${copyEntry(
            "${y}"
          )}],"shellTransform":["a","b"],"repeat":2}"""
      )
    )
    assertEquals(built.toJson.get("behaviors"), None)

  test("a later wait or decorate replaces the earlier one, as before"):
    val built = ok.after(1.milli).decorate("a").after(2.millis).decorate("b").build
    assertEquals(
      built.toJson.get("_behaviors").map(_.render),
      Some("""{"wait":2,"decorate":"b"}""")
    )

  /** `afterBetween` used to compile to a JS `inject` (`function () { return min + random*spread
    * }`), which needs the engine's injection support at serve time. The engine has a native
    * `{min,max}` wait, so the DSL emits that instead — no script, nothing to enable.
    */
  test("afterBetween emits the native range form, not a JS inject"):
    val ranged = ok.afterBetween(100.millis, 500.millis).build.asInstanceOf[Response.Is]
    assertEquals(
      ranged.toJson.get("_behaviors", "wait"),
      Some(parse("""{"min":100,"max":500}"""))
    )

  // The engine samples `min..=max` inclusively; that it *is* inclusive is an engine property this
  // test cannot observe (it is a conformance assertion, #6) — what it pins is that min == max is a
  // legal degenerate range rather than something the builder rejects.
  test("afterBetween tolerates min == max"):
    val same = ok.afterBetween(200.millis, 200.millis).build.asInstanceOf[Response.Is]
    assertEquals(same.toJson.get("_behaviors", "wait"), Some(parse("""{"min":200,"max":200}""")))

  test("afterBetween rejects a range the engine's u64 could not serve"):
    intercept[IllegalArgumentException](ok.afterBetween(500.millis, 100.millis))
    intercept[IllegalArgumentException](ok.afterBetween(-100.millis, 50.millis))

  test("afterInject emits the {inject: <script>} object form"):
    val injected = ok.afterInject("function () { return 42; }").build.asInstanceOf[Response.Is]
    assertEquals(
      injected.toJson.get("_behaviors", "wait"),
      Some(parse("""{"inject":"function () { return 42; }"}"""))
    )

  test("_rift probabilistic faults compose with an is-response"):
    val r = ok.withLatencyFault(probability = 0.5, 1.second).build.asInstanceOf[Response.Is]
    assert(r.rift.flatMap(_.fault).flatMap(_.latency).isDefined)
    val err = ok.withErrorFault(probability = 0.3, status = 503, body = """{"e":1}""").build
    assert(err.asInstanceOf[Response.Is].rift.flatMap(_.fault).flatMap(_.error).isDefined)

  test("withErrorFault carries _rift.fault.error.headers (#57)"):
    val err = ok.withErrorFault(1.0, 503, "DOWN", Map("Retry-After" -> "30")).build
    val error = err.asInstanceOf[Response.Is].rift.flatMap(_.fault).flatMap(_.error).get
    assertEquals(error.headers.entries, Vector("Retry-After" -> "30"))
    assert(
      err.toJson
        .get("_rift", "fault", "error", "headers")
        .contains(parse("""{"Retry-After":"30"}"""))
    )
    // The default (no headers) must omit the key entirely — never emit an empty `"headers": {}`,
    // which would be a silent round-trip regression for the pre-#57 three-arg callers.
    val noHeaders = ok.withErrorFault(0.3, 503, "x").build
    assertEquals(noHeaders.toJson.get("_rift", "fault", "error", "headers"), None)

  test("withLatencyFault rejects an out-of-range probability"):
    intercept[IllegalArgumentException](ok.withLatencyFault(probability = 1.5, 1.second))

  // Issue #153 — a header name outside the RFC 9110 §5.6.2 token grammar is not a header the engine
  // can write faithfully, and it silently defeats every case-insensitive comparison downstream
  // (`equalsIgnoreCase` strips nothing). `" Content-Type"` would ride to the wire *alongside* the
  // serve path's injected Content-Type default, and past the #152 duplicate guard, because neither
  // can equate it with `Content-Type`. Rejected at the call site that wrote it, like the
  // probability guards above. Trimming instead would silently rewrite what the caller asked for.
  private def rejectsName(construct: => Any)(using munit.Location): String =
    intercept[IllegalArgumentException](construct).getMessage

  test("header rejects a name outside the RFC 9110 token grammar, naming it"):
    val msg = rejectsName(ok.header(" Content-Type", "text/plain"))
    assert(msg.contains("' Content-Type'"), msg)

  test("header rejects every malformed name shape"):
    // empty, leading/trailing/interior space, a colon (the field terminator itself), non-ASCII,
    // and control characters
    for bad <- List("", " X", "X ", "X Y", "Content-Type:", "Contenté-Type", "X\tY", "X\nY") do
      intercept[IllegalArgumentException](ok.header(bad, "v"))

  // Quoting the name alone is useless when the offender is invisible: a non-breaking space is the
  // realistic copy-paste-from-docs hazard and renders exactly like a legal name.
  test("header names the offending character by code point, not just the name"):
    // built from the code point rather than pasted: a raw NBSP in source is invisible to review
    val nbsp = 0xa0.toChar
    val msg = rejectsName(ok.header(s"Content${nbsp}Type", "v"))
    assert(msg.contains("U+00A0"), msg)
    assert(msg.contains("index 7"), msg)

  test("header accepts any valid token, whatever its casing or punctuation"):
    // casing is not validation's business — #152 already equates spellings case-insensitively
    assertEquals(
      ok.header("cOnTeNt-TyPe", "v").buildIs.headers.entries,
      Vector("cOnTeNt-TyPe" -> "v")
    )
    // the full tchar punctuation set must survive: rejecting a legal token would be the worse bug
    val tchars = "!#$%&'*+-.^_`|~"
    val exotic = s"x${tchars}9"
    assertEquals(ok.header(exotic, "v").buildIs.headers.entries, Vector(exotic -> "v"))

  test("withErrorFault validates its header names too"):
    val msg = rejectsName(ok.withErrorFault(0.5, 503, "oops", Map(" X" -> "1")))
    assert(msg.contains("' X'"), msg)
    // and a valid one still builds unchanged
    val error = ok
      .withErrorFault(0.5, 503, "oops", Map("X-Err" -> "1"))
      .build
      .asInstanceOf[Response.Is]
      .rift
      .flatMap(_.fault)
      .flatMap(_.error)
      .get
    assertEquals(error.headers.entries, Vector("X-Err" -> "1"))

  test("injectHeader validates its header name too"):
    val msg = rejectsName(proxyTo("http://upstream.example.com").injectHeader(" X", "1"))
    assert(msg.contains("' X'"), msg)
    // a valid one must still reach the built wire shape, not merely fail to throw
    assertEquals(
      proxyTo("http://upstream.example.com")
        .injectHeader("X-Ok", "1")
        .build
        .asInstanceOf[Response.Proxy]
        .proxy
        .injectHeaders,
      Vector("X-Ok" -> "1")
    )
    assert(
      proxyTo("http://upstream.example.com")
        .injectHeader("X-Ok", "1")
        .build
        .isInstanceOf[
          Response.Proxy
        ]
    )

  // Issue #156 — `flowIdFromHeader` splices its name into the engine's `header:<name>` config
  // string, which the engine strips by prefix and matches verbatim, case-insensitively, against
  // inbound headers. A non-token name can never match, and the engine then falls back to the
  // imposter-port flow id for every request: correlated isolation silently becomes one shared flow.
  test("flowIdFromHeader rejects a name outside the RFC 9110 token grammar, naming it"):
    val msg = rejectsName(inMemoryFlowState.flowIdFromHeader("X:Y"))
    assert(msg.contains("'X:Y'"), msg)
    assert(msg.contains("U+003A"), msg)
    assert(msg.contains("index 1"), msg)
    // a leading space is the invisible case: it must be named by code point and position
    val padded = rejectsName(inMemoryFlowState.flowIdFromHeader(" X-Flow"))
    assert(padded.contains("U+0020"), padded)
    assert(padded.contains("index 0"), padded)
    // an empty name has no offending character to name, so it says so instead
    val empty = rejectsName(inMemoryFlowState.flowIdFromHeader(""))
    assert(empty.contains("must not be empty"), empty)

  test("flowIdFromHeader rejects every malformed name shape"):
    for bad <- List("", " X-Flow", "X-Flow ", "X Flow", "X-Flow:", "Flow-Idé", "X\tY", "X\nY") do
      intercept[IllegalArgumentException](inMemoryFlowState.flowIdFromHeader(bad))
    // the validation holds wherever it sits in the chain
    intercept[IllegalArgumentException](inMemoryFlowState.ttl(5.minutes).flowIdFromHeader(""))

  // #216 — engine 0.22.0 stopped reading `flowState.backend` (the Redis backend is gone), and
  // rift-java 0.3.8 no longer writes it. The DSL writes only what the engine reads.
  test("inMemoryFlowState writes ttlSeconds and flowIdSource, and no backend key"):
    assertEquals(
      imposter("a")
        .flowState(inMemoryFlowState.ttl(5.minutes).flowIdFromHeader("X-Flow-Id"))
        .build
        .toJson
        .get("_rift", "flowState")
        .map(_.render),
      Some("""{"ttlSeconds":300,"flowIdSource":"header:X-Flow-Id"}""")
    )
    assertEquals(
      imposter("a")
        .flowState(inMemoryFlowState)
        .build
        .toJson
        .get("_rift", "flowState")
        .map(_.render),
      Some("{}")
    )

  test("the removed Redis flow-state surface no longer compiles"):
    def errorsNaming(errors: String, name: String): Unit =
      assert(errors.contains("is not a member of") && errors.contains(name), errors)
    errorsNaming(compileErrors("""rift.dsl.redisFlowState("redis://h:6379")"""), "redisFlowState")
    errorsNaming(compileErrors("""rift.model.RedisConfig("redis://h:6379")"""), "RedisConfig")
    errorsNaming(compileErrors("rift.model.FlowStateBackend.InMemory"), "FlowStateBackend")

  test("flowIdFromHeader writes a valid token into flowIdSource unchanged"):
    def source(b: FlowStateConfigBuilder): Option[Json] =
      imposter("a").flowState(b).build.toJson.get("_rift", "flowState", "flowIdSource")
    assertEquals(
      source(inMemoryFlowState.ttl(5.minutes).flowIdFromHeader("X-Flow-Id")),
      Some(Json.Str("header:X-Flow-Id"))
    )
    val exotic = "x!#$%&'*+-.^_`|~9"
    assertEquals(
      source(inMemoryFlowState.flowIdFromHeader(exotic)),
      Some(Json.Str("header:x!#$%&'*+-.^_`|~9"))
    )

  // #221 — a block decoded from the engine's `behaviors` array keeps the array spelling, and the
  // chainers merge into its existing step: two shellTransform commands then sit in one step. Engine
  // 0.25.0 refuses a list inside an array element, so the step must go out as one element each.
  test("extending a decoded behaviors array through the chainers writes one element per entry"):
    val decoded = Behaviors
      .fromJson(Json.parse("""[{"shellTransform":"a"}]""").fold(e => fail(e.toString), identity))
      .fold(e => fail(e.toString), identity)
    val written = new IsResponseBuilder(Some(200), behaviorsValue = decoded)
      .shellTransform("b", "c")
      .build
      .toJson
    assertEquals(
      written.get("behaviors").map(_.render),
      Some("""[{"shellTransform":"a"},{"shellTransform":"b"},{"shellTransform":"c"}]""")
    )
    assertEquals(written.get("_behaviors"), None)

  // Issue #173 — the behavior chainers now exist on proxy and inject responses too, and repeat on
  // fault and rift-script ones. Each writes the same `_behaviors` object an is-response does.
  private def behaviorsOf(r: ResponseBuilder): Option[String] =
    r.build.toJson.get("_behaviors").map(_.render)

  test("proxy and inject responses take the behavior chainers"):
    assertEquals(
      behaviorsOf(proxyTo("http://o").decorate("f").after(100.millis)),
      Some("""{"wait":100,"decorate":"f"}""")
    )
    assertEquals(
      behaviorsOf(inject("function () {}").shellTransform("a").repeat(2)),
      Some("""{"shellTransform":["a"],"repeat":2}""")
    )

  test("proxy recording settings stay distinct from the proxy response's own behaviors"):
    val built = proxyTo("http://o").decorateWith("rec").addWaitBehavior.decorate("run").build
    val json = built.toJson
    assertEquals(json.get("proxy", "addDecorateBehavior"), Some(Json.Str("rec")))
    assertEquals(json.get("proxy", "addWaitBehavior"), Some(Json.Bool(true)))
    assertEquals(json.get("_behaviors").map(_.render), Some("""{"decorate":"run"}"""))

  test("fault and rift-script responses take repeat"):
    assertEquals(
      behaviorsOf(fault(TcpFaultKind.ConnectionResetByPeer).repeat(2)),
      Some("""{"repeat":2}""")
    )
    assertEquals(behaviorsOf(script(Script.rhai("1")).repeat(3)), Some("""{"repeat":3}"""))

  test("a response with no behaviors writes no block, on every type"):
    List(
      proxyTo("http://o"),
      inject("f"),
      fault(TcpFaultKind.EmptyResponse),
      script(Script.rhai("1"))
    )
      .foreach(r => assertEquals(behaviorsOf(r), None, r.toString))

  test("other response kinds build their wire forms"):
    assert(fault(TcpFaultKind.ConnectionResetByPeer).build.isInstanceOf[Response.Fault])
    assert(inject("function (request) { return {}; }").build.isInstanceOf[Response.Inject])
    assert(proxyTo("https://real.example.com").proxyOnce.build.isInstanceOf[Response.Proxy])
    assert(script(Script.rhai("fn respond(ctx) {}")).build.isInstanceOf[Response.RiftScript])

  // ── AC7: cycling ──────────────────────────────────────────────────────────
  test("thenReply appends responses in cycling order"):
    val stub = on(GET, "/api/resource")
      .reply(status(503).header("Retry-After", "1"))
      .thenReply(status(503))
      .thenReply(ok.json("""{"ok":true}"""))
      .build
    assertEquals(stub.responses.size, 3)
    assertEquals(stub.responses.map(statusOfResponse), Vector(503, 503, 200))

  private def statusOfResponse(r: Response): Int = r match
    case Response.Is(is, _, _, _) =>
      is.statusCode.getOrElse(fail("a cycled response must set an explicit statusCode"))
    case other => fail(s"expected an is-response, got $other")

  // ── AC7: scenarios ────────────────────────────────────────────────────────
  test("scenario builds an FSM with the engine's wire triplet"):
    val stubs = scenario("checkout")
      .startingAt("Started")
      .when("Started", on(POST, "/pay"))
      .respond(ok.json("""{"paid":true}"""))
      .goTo("paid")
      .when("paid", on(GET, "/receipt"))
      .respond(ok.json("""{"receipt":"r-1"}"""))
      .stubs
    assertEquals(stubs.size, 2)
    assertEquals(stubs.head.scenario, Some(ScenarioRef("checkout", Some("Started"), Some("paid"))))
    assertEquals(stubs(1).scenario, Some(ScenarioRef("checkout", Some("paid"), None)))

  // ── AC7: imposters ────────────────────────────────────────────────────────
  test("imposter assembles the documented definition"):
    val d = imposter("users")
      .port(4545)
      .record
      .strictBehaviors
      .defaultResponse(notFound.text("no stub matched"))
      .stub(on(GET, "/api/users/1").reply(ok.json("""{"id":1}""")))
      .build
    assertEquals(d.name, Some("users"))
    assertEquals(d.port.map(Port.value), Some(4545))
    assertEquals(d.recordRequests, true)
    assertEquals(d.strictBehaviors, true)
    assertEquals(d.stubs.size, 1)
    assert(d.defaultResponse.isDefined)

  test("an imposter without an explicit port omits it"):
    assertEquals(imposter("x").build.port, None)

  test("port(0) requests an engine-assigned ephemeral port — wire-equivalent to omitting it"):
    assertEquals(imposter("x").port(0).build.port, None)
    assertEquals(imposter("x").port(0).build.toJson, imposter("x").build.toJson)

  test("port(0) resets a previously-set port back to ephemeral"):
    assertEquals(imposter("x").port(4545).port(0).build.port, None)

  test("a valid explicit port is still bound"):
    assertEquals(imposter("x").port(4545).build.port.map(Port.value), Some(4545))

  test("out-of-range ports are still rejected loudly"):
    intercept[IllegalArgumentException](imposter("x").port(70000).build)
    intercept[IllegalArgumentException](imposter("x").port(-1).build)

  test("imposter .stubs(...) accepts a scenario's stubs"):
    val d = imposter("s")
      .stubs(scenario("c").startingAt("Started").when("Started", get("/a")).respond(ok).stubs)
      .build
    assertEquals(d.stubs.size, 1)

  test("https carries TLS material"):
    val d = imposter("x").https("CERT", "KEY").build
    assertEquals(d.protocol, Protocol.Https)
    assertEquals(d.tls, Some(TlsMaterial("CERT", "KEY")))

  // ── AC4: escape hatches ───────────────────────────────────────────────────
  test("imposterFromJson accepts raw wire JSON"):
    val b = imposterFromJson("""{"port":4545,"protocol":"http","name":"raw"}""")
    assertEquals(b.map(_.build.name), Right(Some("raw")))

  test("stubFromJson accepts raw wire JSON"):
    val b = stubFromJson("""{"predicates":[],"responses":[{"is":{"statusCode":200}}]}""")
    assertEquals(b.map(_.responses.size), Right(1))

  test("the escape hatches return Left on bad input rather than throwing"):
    assert(imposterFromJson("{not json").isLeft)
    assert(stubFromJson("""{"predicates":"wrong type"}""").isLeft)

  // ── AC8: the same expression stubs and verifies ───────────────────────────
  test("a StubBuilder is usable as a RequestMatch"):
    val lookup = on(GET, "/api/users/1").where(header("Accept").contains("json"))
    val asMatch: RequestMatch = lookup
    assertEquals(asMatch.predicates, lookup.reply(ok).build.predicates)

  test("adding a response does not change the predicate part"):
    val lookup = on(GET, "/x").where(query("a").is("1"))
    assertEquals(lookup.reply(ok).build.predicates, (lookup: RequestMatch).predicates)

  // ── #20: proxy write-side combinators + imposter-level _rift.proxy ─────────
  test("proxyTo combinators build the write-side proxy fields"):
    val r = proxyTo("http://origin").proxyOnce.addWaitBehavior
      .injectHeader("X-Trace", "1")
      .injectHeader("X-Env", "test")
      .decorateWith("function () {}")
      .rewritePath("^/api", "/v2")
      .build
      .asInstanceOf[Response.Proxy]
    assertEquals(r.proxy.addWaitBehavior, true)
    assertEquals(r.proxy.injectHeaders, Vector("X-Trace" -> "1", "X-Env" -> "test"))
    assertEquals(r.proxy.addDecorateBehavior, Some("function () {}"))
    assertEquals(r.proxy.pathRewrite, Some(PathRewrite("^/api", "/v2")))

  test("proxyTo composes the write-side fields with mode and generators"):
    val r = proxyTo("http://origin").proxyTransparent
      .generateBy(RequestField.Method, RequestField.Path)
      .addWaitBehavior
      .build
      .asInstanceOf[Response.Proxy]
    assertEquals(r.proxy.mode, ProxyMode.ProxyTransparent)
    assertEquals(r.proxy.predicateGenerators.size, 2)
    assertEquals(r.proxy.addWaitBehavior, true)

  test("proxyTo emits nothing extra when no write-side field is set"):
    val json = proxyTo("http://origin").build.asInstanceOf[Response.Proxy].proxy.toJson
    assertEquals(json.get("addWaitBehavior"), None)
    assertEquals(json.get("injectHeaders"), None)
    assertEquals(json.get("pathRewrite"), None)

  // Issue #158 — proxyConfig, metrics and recordMatches are deprecated: no engine acts on the keys
  // they emit. Each call below is deliberate and suppresses exactly that warning; the wire they
  // write must not change.
  test("imposter.proxyConfig builds the _rift.proxy block"):
    @nowarn("cat=deprecation")
    val d = imposter("api")
      .proxyConfig(upstream("origin.internal", 8443, "https"), connectionPool(50, 30))
      .build
    assertEquals(
      d.rift.flatMap(_.proxy),
      Some(
        ProxyConfig(
          Some(UpstreamConfig("origin.internal", 8443, "https")),
          Some(ConnectionPoolConfig(50, 30L))
        )
      )
    )

  test("imposter.proxyConfig composes with the other _rift blocks"):
    @nowarn("cat=deprecation")
    val d = imposter("api").flowState(inMemoryFlowState).proxyConfig(upstream("h", 80)).build
    assert(d.rift.flatMap(_.flowState).isDefined)
    assert(d.rift.flatMap(_.proxy).flatMap(_.upstream).isDefined)

  // ── issue #90: typed equals ────────────────────────────────────────────────
  // `equals` and `deepEquals` are distinct engine operators. Until now only `deepEquals` could
  // take a structured value; `is` was String-only, so "equals-match this JSON/number/boolean"
  // was inexpressible.
  test("is(Json) builds an equals predicate over a structured value, not deepEquals"):
    val rendered =
      onRequest
        .where(body.is(Json.obj("a" -> Json.Num(BigDecimal(1)))))
        .reply(ok)
        .build
        .toJson
        .render
    assert(rendered.contains("\"equals\""), rendered)
    assert(!rendered.contains("deepEquals"), rendered)
    assert(rendered.contains("\"a\""), rendered)

  test("is[A] encodes through JsonBody — numbers and booleans stay unquoted"):
    val n = onRequest.where(query("page").is(2)).reply(ok).build.toJson.render
    assert(n.contains("\"equals\""), n)
    assert(n.contains("\"page\":2"), n)
    val b = onRequest.where(header("x-flag").is(true)).reply(ok).build.toJson.render
    assert(b.contains("\"x-flag\":true"), b)

  // Guards source compatibility: the String overload must still win for a String literal, and
  // must render exactly as it did before the typed overloads existed.
  test("is(String) still selects the String overload and renders unchanged"):
    val rendered = onRequest.where(body.is("A")).reply(ok).build.toJson.render
    assert(rendered.contains("\"equals\""), rendered)
    assert(rendered.contains("\"body\":\"A\""), rendered)

  test("is and deepEquals render different operators for the same value"):
    val value = Json.obj("a" -> Json.Num(BigDecimal(1)))
    val equalsRendered = onRequest.where(body.is(value)).reply(ok).build.toJson.render
    val deepRendered = onRequest.where(body.deepEquals(value)).reply(ok).build.toJson.render
    assert(equalsRendered.contains("\"equals\""), equalsRendered)
    assert(!equalsRendered.contains("deepEquals"), equalsRendered)
    assert(deepRendered.contains("deepEquals"), deepRendered)

  test("the typed overload composes with jsonPath selectors"):
    val rendered = onRequest.where(body.jsonPath("$.n").is(5)).reply(ok).build.toJson.render
    assert(rendered.contains("\"equals\""), rendered)
    assert(rendered.toLowerCase.contains("jsonpath"), rendered)

  // ── issue #93: shellTransform builder method ───────────────────────────────
  // The model round-tripped `_behaviors.shellTransform` and the facade translates it, but
  // IsResponseBuilder had no way to set it — a user had to hand-build Behaviors or raw JSON.
  test("shellTransform emits the array wire form"):
    val rendered = ok.shellTransform("cmd1", "cmd2").build.toJson.render
    assert(rendered.contains("shellTransform"), rendered)
    assert(rendered.contains("cmd1") && rendered.contains("cmd2"), rendered)

  test("repeated shellTransform calls append rather than replace"):
    val r = ok.shellTransform("a").shellTransform("b").build
    r match
      case Response.Is(_, behaviors, _, _) =>
        assertEquals(behaviors.entries, Vector(Behavior.ShellTransform(Vector("a", "b"), false)))
      case other => fail(s"expected an is-response, got $other")

  // Zero args is a no-op, not an error: an empty shellTransform is omitted by `toJson`, so there
  // is no invalid state to reject.
  test("shellTransform with no commands emits nothing"):
    val rendered = ok.shellTransform().build.toJson.render
    assert(!rendered.contains("shellTransform"), rendered)

  test("a shellTransform response round-trips through decode"):
    val encoded = ok.shellTransform("tr a-z A-Z").build.toJson
    val decoded = Response.fromJson(encoded).fold(e => fail(e.toString), identity)
    decoded match
      case Response.Is(_, behaviors, _, _) =>
        assertEquals(
          behaviors.entries,
          Vector(Behavior.ShellTransform(Vector("tr a-z A-Z"), false))
        )
      case other => fail(s"expected an is-response, got $other")

  // ── issue #91: ImposterSpec parity fields ─────────────────────────────────
  // host/serviceName/serviceInfo are modelled by the facade record but were absent here, so they
  // decoded into `extra` — the bytes survived but typed reads missed them and the builder could
  // not write them at all.
  test("host, serviceName and serviceInfo reach the wire as top-level keys"):
    val info = Json.obj("team" -> Json.Str("payments"))
    val rendered = imposter("api")
      .host("127.0.0.1")
      .serviceName("billing")
      .serviceInfo(info)
      .build
      .toJson
      .render
    assert(rendered.contains("\"host\":\"127.0.0.1\""), rendered)
    assert(rendered.contains("\"serviceName\":\"billing\""), rendered)
    assert(rendered.contains("\"serviceInfo\""), rendered)
    assert(rendered.contains("payments"), rendered)

  test("metrics sets the _rift.metrics block"):
    @nowarn("cat=deprecation")
    val built = imposter("api").metrics(9091).build
    assertEquals(
      built.toJson.get("_rift", "metrics").map(_.render),
      Some("""{"enabled":true,"port":9091}""")
    )

  test("recordMatches still writes recordMatches: true"):
    @nowarn("cat=deprecation")
    val built = imposter("api").recordMatches.build
    assertEquals(built.toJson.get("recordMatches"), Some(Json.Bool(true)))

  // The deprecation is of the builders, not of the keys: a document that carries them still reads
  // and writes back unchanged, and doing so goes through no deprecated method.
  test("imposterFromJson keeps recordMatches, _rift.metrics and _rift.proxy unchanged"):
    val raw =
      """{"port":4545,"protocol":"http","recordMatches":true,"_rift":{"metrics":{"enabled":true,"port":9091},"proxy":{"upstream":{"host":"origin","port":8443,"protocol":"https"},"connectionPool":{"maxIdlePerHost":50,"idleTimeoutSecs":30}}}}"""
    val written = imposterFromJson(raw).fold(e => fail(e.toString), _.build.toJson)
    assert(written.semanticEquals(parse(raw)), written.render)

  test("the new fields decode into typed fields and no longer land in extra"):
    val doc = Json.obj(
      "name" -> Json.Str("api"),
      "host" -> Json.Str("0.0.0.0"),
      "serviceName" -> Json.Str("billing"),
      "serviceInfo" -> Json.obj("team" -> Json.Str("payments"))
    )
    val decoded = ImposterDefinition.fromJson(doc).fold(e => fail(e.toString), identity)
    assertEquals(decoded.host, Some("0.0.0.0"))
    assertEquals(decoded.serviceName, Some("billing"))
    assert(decoded.serviceInfo.isDefined, decoded.serviceInfo.toString)
    val extraKeys = decoded.extra.map(_._1)
    assert(!extraKeys.contains("host"), extraKeys.toString)
    assert(!extraKeys.contains("serviceName"), extraKeys.toString)
    assert(!extraKeys.contains("serviceInfo"), extraKeys.toString)

  test("a document carrying all three round-trips decode -> encode -> decode"):
    val doc = Json.obj(
      "name" -> Json.Str("api"),
      "host" -> Json.Str("10.0.0.1"),
      "serviceName" -> Json.Str("svc"),
      "serviceInfo" -> Json.obj("k" -> Json.Str("v"))
    )
    val once = ImposterDefinition.fromJson(doc).fold(e => fail(e.toString), identity)
    val twice = ImposterDefinition.fromJson(once.toJson).fold(e => fail(e.toString), identity)
    assertEquals(twice, once)

  test("absent fields emit nothing"):
    val rendered = imposter("api").build.toJson.render
    assert(!rendered.contains("\"host\""), rendered)
    assert(!rendered.contains("serviceName"), rendered)
    assert(!rendered.contains("serviceInfo"), rendered)

  // ── issue #113: the persisted `enabled` config field (rift#818, engine 0.16.0) ─────────────
  // `enabled` was promoted from a runtime-only flag to persisted config: engine default true,
  // serialized only when false. The bytes already survived via `extra`, but typed reads missed
  // the field and the DSL could not author a paused imposter at all — the #91 shape exactly.
  test("imposter.disabled emits enabled:false"):
    val rendered = imposter("api").disabled.build.toJson.render
    assert(rendered.contains("\"enabled\":false"), rendered)

  test("an enabled imposter emits no enabled key"):
    // The byte-identity guarantee for every document written before the field existed.
    val rendered = imposter("api").build.toJson.render
    assert(!rendered.contains("enabled"), rendered)

  test("enabled:false decodes into the typed field and no longer lands in extra"):
    val doc = Json.obj("name" -> Json.Str("api"), "enabled" -> Json.Bool(false))
    val decoded = ImposterDefinition.fromJson(doc).fold(e => fail(e.toString), identity)
    assertEquals(decoded.enabled, false)
    assert(!decoded.extra.map(_._1).contains("enabled"), decoded.extra.toString)

  test("a paused document round-trips decode -> encode -> decode"):
    val doc = Json.obj("name" -> Json.Str("api"), "enabled" -> Json.Bool(false))
    val once = ImposterDefinition.fromJson(doc).fold(e => fail(e.toString), identity)
    val twice = ImposterDefinition.fromJson(once.toJson).fold(e => fail(e.toString), identity)
    assertEquals(twice, once)

  test("an explicit enabled:true decodes to true and normalizes to absent on re-encode"):
    // Same normalization the other boolean flags already apply to an explicitly-written default.
    // It is genuinely lossy: `semanticEquals` compares object sizes, so absent is NOT equal to an
    // explicit `true`, and a document spelling the default out would no longer survive the corpus
    // round-trip gate. Safe only because no fixture spells it — verified against
    // sdk-conformance-v0.16.0 and the vendored examples, neither of which carries the key at all.
    val doc = Json.obj("name" -> Json.Str("api"), "enabled" -> Json.Bool(true))
    val decoded = ImposterDefinition.fromJson(doc).fold(e => fail(e.toString), identity)
    assertEquals(decoded.enabled, true)
    assert(!decoded.toJson.render.contains("enabled"), decoded.toJson.render)

  test("imposterFromJson carries a paused imposter through the builder"):
    // `fromDefinition` not threading the flag would silently re-enable a paused imposter on a
    // DSL round-trip — a wrong-but-quiet result, which is worse than a decode failure.
    val builder = imposterFromJson("""{"name":"api","enabled":false}""")
      .fold(e => fail(e.toString), identity)
    assertEquals(builder.build.enabled, false)
    assert(builder.build.toJson.render.contains("\"enabled\":false"), builder.build.toJson.render)

  test("a paused builder can be un-paused"):
    val builder = imposterFromJson("""{"name":"api","enabled":false}""")
      .fold(e => fail(e.toString), identity)
    val resumed = builder.enabled.build
    assertEquals(resumed.enabled, true)
    assert(!resumed.toJson.render.contains("enabled"), resumed.toJson.render)
