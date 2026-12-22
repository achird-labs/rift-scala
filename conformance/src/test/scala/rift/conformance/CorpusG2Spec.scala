package rift.conformance

import scala.concurrent.duration.*

import zio.test.*

import rift.dsl.*
import rift.json.Json
import rift.model.*

/** G2 — DSL expressibility (engine-free, UNCONDITIONAL).
  *
  * For a selected subset of fixtures, re-author the imposter using `rift.dsl` and assert the built
  * `ImposterDefinition.toJson` `semanticEquals` the fixture exactly. The point isn't "cover every
  * fixture" — it's proving the DSL CAN express the pure-DSL-shaped ones exactly, and loudly
  * documenting which it can't and why (the honest parity picture; G1 above already proves every
  * fixture round-trips at the raw-JSON level regardless).
  *
  * Three buckets, keyed by fixture id (`coverageIsComplete` below pins that every corpus fixture
  * lands in exactly one):
  *
  *   - `dslExpressible` — re-authored and asserted byte-for-byte (mod key order) equal to the
  *     fixture.
  *   - `dslExpressibleModuloVerify` — same, but compared against the fixture with `_verify` blocks
  *     stripped first. `_verify` is corpus/test-harness replay metadata (`README.md`'s "the replay
  *     contract" step 2) — it is not part of any modeled wire type (`Stub.modeledKeys` doesn't
  *     include it) and no DSL builder sets it, so no DSL-built stub can ever carry it. That's not a
  *     DSL authoring gap, it's scope: the DSL authors imposter *behavior*; `_verify` only exists to
  *     drive this corpus's own replay assertions (G3). G1 already proves `_verify` itself survives
  *     the raw round-trip untouched. This bucket also drops an inert `_rift.flowState.backend:
  *     "inmemory"` before comparing (see `stripInertBackend`), and reads a bare-object
  *     `_behaviors.copy`/`lookup` as the one-element array the DSL writes (see `arrayBareEntries`).
  *   - `notDslExpressible` — a one-line reason each: either an engine feature gated behind a
  *     `requires` capability beyond the typed DSL's authoring surface (injection/proxy scripting),
  *     or a genuine DSL surface gap this run surfaced.
  */
object CorpusG2Spec extends ZIOSpecDefault:

  private def fixtureById(id: String): Fixture =
    Corpus.fixtures.find(_.id == id).getOrElse(sys.error(s"no such corpus fixture: $id"))

  /** Strips `_verify` keys at every nesting level — see the `dslExpressibleModuloVerify` note above
    * for why that's a legitimate normalization for this gate rather than a fudge.
    */
  private def stripVerify(json: Json): Json = json match
    case Json.Obj(fields) =>
      Json.Obj(fields.collect { case (k, v) if k != "_verify" => k -> stripVerify(v) })
    case Json.Arr(items) => Json.Arr(items.map(stripVerify))
    case other => other

  /** Rewrites a bare-object `_behaviors.copy` / `_behaviors.lookup` as the one-element array the
    * DSL writes. Mountebank and the engine read the two spellings the same (the model decodes both
    * and keeps which one it saw), and rift.dsl always authors the array, so the corpus's bare
    * spelling is a difference of form, not of content (#214). Nothing else is rewritten.
    */
  private[conformance] def arrayBareEntries(json: Json): Json = json match
    case Json.Obj(fields) =>
      Json.Obj(fields.map {
        case ("_behaviors", Json.Obj(bs)) =>
          "_behaviors" -> Json.Obj(bs.map {
            case (k @ ("copy" | "lookup"), entry: Json.Obj) => k -> Json.Arr(Vector(entry))
            case other => other
          })
        case (k, v) => k -> arrayBareEntries(v)
      })
    case Json.Arr(items) => Json.Arr(items.map(arrayBareEntries))
    case other => other

  /** Drops `_rift.flowState.backend` when it is `"inmemory"`, which the engine-canonical corpus
    * still writes. Engine 0.22.0 removed every other backend and stopped reading the key
    * (rift#1336, rift#1463), so it is inert, and rift.dsl no longer writes it (#216), as rift-java
    * 0.3.8 does not. Any other value is left in place, so a fixture naming a real backend would
    * still fail.
    */
  private[conformance] def stripInertBackend(json: Json): Json = json match
    case Json.Obj(top) =>
      Json.Obj(top.map {
        case ("_rift", Json.Obj(rift)) =>
          "_rift" -> Json.Obj(rift.map {
            case ("flowState", Json.Obj(fs)) =>
              "flowState" -> Json.Obj(fs.filterNot(_ == ("backend" -> Json.Str("inmemory"))))
            case kv => kv
          })
        case kv => kv
      })
    case other => other

  // ── 01 · Basic REST API — pure REST: equals/and/matches predicates, cycling responses. ─────────
  private def build01: ImposterDefinition =
    imposter("01 · Basic REST API")
      .port(4501)
      .record
      .defaultResponse(
        notFound
          .header("Content-Type", "application/json")
          .json("""{"error":"not found","hint":"see README for the route list"}""")
      )
      .stub(get("/health").named("Health check").reply(ok.text("OK")))
      .stub(
        get("/api/products")
          .named("List products (JSON array body)")
          .reply(
            ok.header("Content-Type", "application/json")
              .json(
                """[{"id":123,"name":"Widget","price":9.99},{"id":456,"name":"Gadget","price":19.99}]"""
              )
          )
      )
      .stub(
        onRequest
          .where(allOf(method.is("GET"), path.matches("""^/api/products/\d+$""")))
          .named("Get one product by numeric id (regex path)")
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"id":123,"name":"Widget","price":9.99}""")
          )
      )
      .stub(
        post("/api/products")
          .named("Create product")
          .reply(
            status(201)
              .header("Content-Type", "application/json")
              .header("Location", "/api/products/999")
              .json("""{"id":999,"message":"created"}""")
          )
      )
      .stub(
        onRequest
          .where(allOf(method.is("DELETE"), path.matches("""^/api/products/\d+$""")))
          .named("Delete product (no content)")
          .reply(status(204))
      )
      .stub(
        get("/api/rotating")
          .named("Response cycling — three responses served round-robin")
          .reply(ok.json("""{"served":"first"}"""))
          .thenReply(ok.json("""{"served":"second"}"""))
          .thenReply(ok.json("""{"served":"third"}"""))
      )
      .build

  // ── 15 · Predicate modifiers — contains/endsWith/except/deepEquals/exists:false. ────────────────
  private def build15: ImposterDefinition =
    imposter("15 · Predicate modifiers (issue #254 §D1)")
      .port(4515)
      .record
      .defaultResponse(
        notFound
          .header("Content-Type", "application/json")
          .json("""{"error":"no predicate matched"}""")
      )
      .stub(
        onRequest
          .where(body.contains("needle"))
          .named("contains — body contains 'needle'")
          .reply(ok.text("contains"))
      )
      .stub(
        onRequest
          .where(path.endsWith("/end"))
          .named("endsWith — path ends with /end")
          .reply(ok.text("endsWith"))
      )
      .stub(
        onRequest
          .where(path.is("/v"))
          .except("[0-9]+")
          .named("except — strip digits before comparing path to /v")
          .reply(ok.text("except"))
      )
      .stub(
        onRequest
          // `query("a").deepEquals(...)` wraps its value under `{"query":{"a": ...}}` — structurally
          // identical to the fixture's whole-query deepEquals shape, even though the DSL's own intent
          // for this combinator is field-scoped comparison rather than whole-map comparison.
          .where(query("a").deepEquals(Json.Str("1")))
          .named("deepEquals — query must be EXACTLY {a:1} (extra keys rejected)")
          .reply(ok.text("deep"))
      )
      .stub(
        onRequest
          .where(header("X-Skip").notExists)
          .where(path.is("/noskip"))
          .named("exists:false — header X-Skip must be ABSENT")
          .reply(ok.text("absent"))
      )
      .build

  // ── 04 · Fault Injection — _rift.fault latency/error/tcp, bare and probabilistic forms. ─────────
  private def build04: ImposterDefinition =
    imposter("04 · Fault Injection (_rift.fault)")
      .port(4504)
      .record
      .stub(
        onRequest
          .where(path.is("/faults/latency"))
          .named("Latency — always add 500-2000ms")
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"endpoint":"/faults/latency","note":"random latency 500-2000ms"}""")
              .withLatencyFault(1.0, 500.millis.to(2.seconds))
          )
      )
      .stub(
        onRequest
          .where(path.is("/faults/sometimes-slow"))
          .named("Latency — 50% chance of a fixed 1s delay")
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"endpoint":"/faults/sometimes-slow","note":"50% chance of +1000ms"}""")
              .withLatencyFault(0.5, 1.second)
          )
      )
      .stub(
        onRequest
          .where(path.is("/faults/flaky"))
          .named("Error — 30% chance of a 503 instead of the happy body")
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"endpoint":"/faults/flaky","note":"30% chance of 503"}""")
              .withErrorFault(
                0.3,
                503,
                """{"error":"service temporarily unavailable","code":"FLAKY"}"""
              )
          )
      )
      .stub(
        onRequest
          .where(path.is("/faults/chaos"))
          .named("Combined — 70% latency AND 20% error (chaos)")
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"endpoint":"/faults/chaos","note":"70% latency + 20% error"}""")
              .withLatencyFault(0.7, 200.millis.to(800.millis))
              .withErrorFault(0.2, 500, """{"error":"internal chaos"}""")
          )
      )
      .stub(
        onRequest
          .where(path.is("/faults/tcp-reset"))
          .named("TCP — reset the connection (no HTTP response at all)")
          .reply(
            ok.text("you will never see this").withTcpFault(TcpFaultKind.ConnectionResetByPeer)
          )
      )
      .stub(
        onRequest
          .where(path.is("/faults/tcp-flaky"))
          .named("TCP — reset the connection 10% of the time (probabilistic object form)")
          .reply(
            ok.header("Content-Type", "application/json")
              .json(
                """{"endpoint":"/faults/tcp-flaky","note":"10% chance of a connection reset"}"""
              )
              .withTcpFault(0.1, TcpFaultKind.ConnectionResetByPeer)
          )
      )
      .stub(
        onRequest
          .where(path.is("/faults/healthy"))
          .named("Baseline — no fault, for comparison")
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"status":"healthy","note":"no faults injected"}""")
          )
      )
      .build

  // ── 10 · Correlated isolation — _rift.flowState + per-stub `.inSpace`. ──────────────────────────
  private def build10: ImposterDefinition =
    imposter("10 · Correlated isolation (one port, partitioned by a header)")
      .port(4510)
      .record
      .flowState(inMemoryFlowState.ttl(300.seconds).flowIdFromHeader("X-Mock-Space"))
      .stub(
        onRequest
          .where(path.is("/data"))
          .inSpace(flowIdOrDie("alice"))
          .named("space=alice — only matches requests with X-Mock-Space: alice")
          .reply(ok.json("""{"owner":"alice","items":[1,2]}"""))
      )
      .stub(
        onRequest
          .where(path.is("/data"))
          .inSpace(flowIdOrDie("bob"))
          .named("space=bob — isolated from alice")
          .reply(ok.json("""{"owner":"bob","items":[9]}"""))
      )
      .stub(
        onRequest
          .where(path.is("/health"))
          .named("global (no space) — matches any caller")
          .reply(ok.text("OK"))
      )
      .build

  private def flowIdOrDie(value: String): FlowId =
    FlowId.from(value).getOrElse(sys.error(s"invalid flow id: $value"))

  // ── 11 · Headers/templates — multi-value headers, serve-time date templates, CORS/forward. ─────
  private def build11: ImposterDefinition =
    imposter("11 · Multi-value headers, date templates, defaultResponse/defaultForward, CORS")
      .port(4511)
      .allowCors
      .defaultForward("http://localhost:4501")
      .stub(
        onRequest
          .where(path.is("/cookies"))
          .named("multi-value headers — two Set-Cookie lines on the wire (#238)")
          .reply(
            ok.header("Set-Cookie", "sessionId=abc")
              .header("Set-Cookie", "theme=dark")
              .header("X-Single", "one")
              .text("two cookies set")
          )
      )
      .stub(
        onRequest
          .where(path.is("/token"))
          .named("serve-time date templates — {{DAYS+N}}/{{MONTHS+N}}/{{NOW}} (#195)")
          .reply(
            ok.header("Content-Type", "application/json")
              // The placeholder body is a JSON *string* value on the wire (escaped quotes inside),
              // not a JSON object — `.text`, not `.json`, is what reproduces that shape.
              .text("""{"issued":"{{NOW}}","expires":"{{DAYS+30}}","renewal":"{{MONTHS+12}}"}""")
          )
      )
      .build

  // ── 02 · Predicate Showcase — the full predicate vocabulary, incl. explicit caseSensitive:false. ─
  private def build02: ImposterDefinition =
    imposter("02 · Predicate Showcase")
      .port(4502)
      .record
      .defaultResponse(
        status(400)
          .header("Content-Type", "application/json")
          .json(
            """{"error":"no predicate matched","hint":"see README §02 for matching requests"}"""
          )
      )
      .stub(
        get("/eq")
          .named("equals — exact path + method")
          .reply(ok.json("""{"matched":"equals"}"""))
      )
      .stub(
        onRequest
          .where(path.is("/case"))
          // The gap #57 closes: `caseSensitive(false)` forces the explicit `false` the fixture pins,
          // which the old `caseSensitive` (true-only) builder could not author.
          .caseSensitive(false)
          .named("equals caseSensitive=false — /CaSe matches /case")
          .reply(ok.json("""{"matched":"equals-caseInsensitive"}"""))
      )
      .stub(
        onRequest
          .where(query("a").deepEquals(Json.Str("1")))
          .caseSensitive
          .named("deepEquals — query must be EXACTLY {a:1}")
          .reply(ok.json("""{"matched":"deepEquals"}"""))
      )
      .stub(
        onRequest
          .where(body.contains("needle"))
          .named("contains — body contains 'needle'")
          .reply(ok.json("""{"matched":"contains"}"""))
      )
      .stub(
        onRequest
          .where(path.startsWith("/start"))
          .named("startsWith — path starts with /start")
          .reply(ok.json("""{"matched":"startsWith"}"""))
      )
      .stub(
        onRequest
          .where(path.endsWith("/end"))
          .named("endsWith — path ends with /end")
          .reply(ok.json("""{"matched":"endsWith"}"""))
      )
      .stub(
        onRequest
          .where(path.matches("^/id/[0-9]+$"))
          .named("matches — regex path /id/<digits>")
          .reply(ok.json("""{"matched":"matches"}"""))
      )
      .stub(
        onRequest
          .where(header("Authorization").exists)
          .named("exists — Authorization header present")
          .reply(ok.json("""{"matched":"exists-header"}"""))
      )
      .stub(
        onRequest
          .where(anyOf(path.is("/red"), path.is("/blue")))
          .named("or — path is /red OR /blue")
          .reply(ok.json("""{"matched":"or"}"""))
      )
      .stub(
        onRequest
          .where(allOf(path.is("/open"), not(header("Authorization").exists)))
          .named("not — path is /open and has NO Authorization header")
          .reply(ok.json("""{"matched":"not"}"""))
      )
      .stub(
        onRequest
          .where(body.jsonPath("$.type").is("order"))
          .named("jsonpath — JSON body where $.type == 'order'")
          .reply(ok.json("""{"matched":"jsonpath"}"""))
      )
      .stub(
        onRequest
          .where(body.xpath("string(//user/@role)").is("admin"))
          .named("xpath — XML body where //user/@role == 'admin'")
          .reply(ok.json("""{"matched":"xpath"}"""))
      )
      .build

  // ── 17 · Extended faults — error fault body/headers (the #57 gap), latency range. ───────────────
  private def build17: ImposterDefinition =
    imposter("17 · Extended faults — error body/headers, latency range (issue #254 §D5)")
      .port(4517)
      .record
      .stub(
        onRequest
          .where(path.is("/err"))
          .named("error fault — custom status, body and headers")
          // The gap #57 closes: `withErrorFault` now carries `_rift.fault.error.headers`.
          .reply(ok.withErrorFault(1.0, 503, "DOWN", Map("Retry-After" -> "30")))
      )
      .stub(
        onRequest
          .where(path.is("/slow"))
          .named("latency fault — random range 300-600ms")
          .reply(ok.text("slow").withLatencyFault(1.0, 300.millis.to(600.millis)))
      )
      .build

  // ── 03 · Behaviors — wait, repeat, decorate, copy and a regex-keyed lookup (#214). ──────────
  private def build03: ImposterDefinition =
    imposter("03 · Behaviors (wait, repeat, decorate, copy, lookup)")
      .port(4503)
      .record
      .stub(
        onRequest
          .where(path.is("/slow"))
          .named("wait — fixed 1500ms delay")
          .reply(ok.json("""{"note":"delayed 1.5s"}""").after(1500.millis))
      )
      .stub(
        onRequest
          .where(path.is("/slow-range"))
          .named("wait — random delay between 200ms and 1200ms")
          .reply(ok.json("""{"note":"delayed 200-1200ms"}""").afterBetween(200.millis, 1200.millis))
      )
      .stub(
        onRequest
          .where(path.is("/retry-me"))
          .named("repeat — fail 503 twice, then 200 (sequence cycles)")
          .reply(status(503).json("""{"error":"try again"}""").repeat(2))
          .thenReply(ok.json("""{"ok":true}"""))
      )
      .stub(
        onRequest
          .where(path.is("/decorated"))
          .named(
            "decorate — JS post-processes the response (adds a header) [needs --allow-injection]"
          )
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"decorated":false}""")
              .decorate(
                "function (request, response) { response.headers['X-Decorated-By'] = 'rift'; " +
                  "response.body = response.body.replace('false', 'true'); }"
              )
          )
      )
      .stub(
        onRequest
          .where(path.matches("""^/orders/\d+$"""))
          .named("copy — pull the numeric id out of the path into the body")
          .reply(
            ok.header("Content-Type", "application/json")
              .header("X-Order-Id", "${orderId}")
              .json("""{"orderId":"${orderId}","status":"shipped"}""")
              .copy(path, "${orderId}", regex("""/orders/(\d+)"""))
          )
      )
      .stub(
        onRequest
          .where(path.is("/greet"))
          .named("copy — pull a query parameter (?user=) into the response")
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"greeting":"hello ${user}"}""")
              .copy(query("user"), "${user}", regex("(.*)"))
          )
      )
      .stub(
        onRequest
          .where(path.matches("""^/catalog/\d+$"""))
          .named("lookup — enrich the response from data/products.csv by id in the path")
          .reply(
            ok.header("Content-Type", "application/json")
              .json(
                """{"id":"${row}[id]","name":"${row}[name]","price":"${row}[price]","category":"${row}[category]"}"""
              )
              .lookup(
                copyFrom(path),
                "data/products.csv",
                "id",
                "${row}",
                extractWith = regex("""/catalog/(\d+)""")
              )
          )
      )
      .build

  // ── 16 · Advanced behaviors — header/jsonpath copy, regex lookup key, bare wait script (#214). ─
  private def build16: ImposterDefinition =
    imposter("16 · Advanced behaviors (issue #254 §D3)")
      .port(4516)
      .record
      .stub(
        onRequest
          .where(path.is("/from-header"))
          .named("copy — from a request header into the body")
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"requestId":"${rid}"}""")
              .copy(header("X-Request-Id"), "${rid}", regex(".*"))
          )
      )
      .stub(
        onRequest
          .where(path.is("/from-json"))
          .named("copy — extract a JSON field from the body via jsonpath")
          .reply(ok.text("who=${who}").copy(body, "${who}", jsonPathUsing("$.user.name")))
      )
      .stub(
        onRequest
          .where(path.matches("^/catalog/[0-9]+$"))
          .named("lookup — enrich the response from products.csv by id")
          .reply(
            ok.header("Content-Type", "application/json")
              .json("""{"name":"${row}[name]","price":"${row}[price]"}""")
              .lookup(
                copyFrom(path),
                "data/products.csv",
                "id",
                "${row}",
                extractWith = regex("/catalog/([0-9]+)")
              )
          )
      )
      .stub(
        onRequest
          .where(path.is("/slow-fn"))
          .named("wait — JS function returning a fixed delay")
          .reply(ok.text("waited").afterScript("function(){ return 400; }"))
      )
      .stub(
        onRequest
          .where(path.is("/decorate-rhai"))
          .named("decorate — Rhai native, mutate response body in place")
          .reply(ok.text("orig").decorate("response.body = \"rhai-decorated\";"))
      )
      .build

  private[conformance] val dslExpressible: Map[String, ImposterDefinition] = Map(
    "01-basic-rest" -> build01,
    "15-predicate-modifiers" -> build15,
    "04-fault-injection" -> build04
  )

  private[conformance] val dslExpressibleModuloVerify: Map[String, ImposterDefinition] = Map(
    "10-correlated-isolation" -> build10,
    "11-headers-and-templates" -> build11,
    // Every stub in these two carries a `_verify` block, so they compare exact only once `_verify`
    // is stripped — the DSL surface gaps that used to bar them (explicit `caseSensitive:false`,
    // error-fault headers) are closed by #57.
    "02-predicates" -> build02,
    "03-behaviors" -> build03,
    "16-behaviors-advanced" -> build16,
    "17-faults-and-binary" -> build17
  )

  /** Stubs, by name, that an otherwise-expressible fixture carries and the typed DSL cannot write,
    * each with the reason. They are dropped from the fixture before the comparison, so the rest of
    * the fixture still gates; "every excluded stub exists" fails if an entry goes stale.
    */
  private val dslUnexpressibleStubs: Map[String, (Set[String], String)] = Map(
    "02-predicates" -> (
      Set(
        "keyCaseSensitive=true — stub key X-Tenant matches the Title-Cased header",
        "keyCaseSensitive=true — stub key x-tenant never matches (listener stores X-Tenant)",
        "caseSensitive=true + keyCaseSensitive=false — key relaxed, value strict"
      ),
      "one `equals` over path and headers: the typed DSL writes one field per predicate (only " +
        "`on(method, path)` merges two), so it authors the same match as two predicates"
    )
  )

  private def dropStubs(id: String, json: Json): Json =
    val names = dslUnexpressibleStubs.get(id).fold(Set.empty[String])(_._1)
    json match
      case Json.Obj(fields) if names.nonEmpty =>
        Json.Obj(fields.map {
          case ("stubs", Json.Arr(stubs)) =>
            "stubs" -> Json.Arr(
              stubs.filterNot(stub =>
                stubNames(Json.obj("stubs" -> Json.Arr(Vector(stub)))).exists(names)
              )
            )
          case other => other
        })
      case other => other

  private def stubNames(json: Json): Vector[String] = json match
    case Json.Obj(fields) =>
      fields
        .collect { case ("stubs", Json.Arr(stubs)) => stubs }
        .flatten
        .collect { case Json.Obj(sf) =>
          sf.collect { case ("name", Json.Str(n)) => n }
        }
        .flatten
    case _ => Vector.empty

  private val notDslExpressible: Map[String, String] = Map(
    "05-scripting-engines" -> "requires injection — rhai/javascript scripting engines are an escape-hatch feature.",
    "06-stateful-retry" -> "requires injection — flow-state-driven scripted retries beyond the typed DSL surface.",
    "07-proxy-record" -> "requires proxy — proxy + record/replay is an imposter-level engine behavior, not stub authoring.",
    "13-js-config-decorate" -> "requires injection — Mountebank `config =>` / Rhai decorate conventions.",
    "14-verify-annotations" -> "purpose-built to exercise the `_verify` annotation surface itself, not DSL authoring.",
    "20-migration-compat" -> "Mountebank migration spellings the DSL writes only in canonical form: string statusCode, `rules`, the `behaviors` array, `proxy: null`, `_mode: text`."
  )

  def spec = suite("G2 — DSL expressibility (issue #6, engine-free)")(
    suite("dslExpressible — exact semanticEquals")(
      dslExpressible.toVector.map { (id, built) =>
        test(s"$id is exactly expressible via rift.dsl") {
          assertTrue(built.toJson.semanticEquals(Corpus.imposterJson(fixtureById(id))))
        }
      }*
    ),
    suite("dslExpressibleModuloVerify — exact semanticEquals once `_verify` is stripped")(
      dslExpressibleModuloVerify.toVector.map { (id, built) =>
        test(s"$id is expressible via rift.dsl modulo _verify") {
          assertTrue(
            built.toJson.semanticEquals(
              dropStubs(
                id,
                arrayBareEntries(
                  stripInertBackend(stripVerify(Corpus.imposterJson(fixtureById(id))))
                )
              )
            )
          )
        }
      }*
    ),
    test("every excluded stub exists in its fixture, and its fixture is otherwise expressible") {
      val missing = dslUnexpressibleStubs.toVector.flatMap { case (id, (names, _)) =>
        val present = stubNames(Corpus.imposterJson(fixtureById(id))).toSet
        names.filterNot(present).map(n => s"$id: $n")
      }
      assertTrue(
        missing.isEmpty,
        dslUnexpressibleStubs.keySet.subsetOf(
          dslExpressible.keySet ++ dslExpressibleModuloVerify.keySet
        )
      )
    },
    test("stripInertBackend drops only _rift.flowState.backend == \"inmemory\"") {
      def strip(s: String): String =
        stripInertBackend(
          Json.parse(s).fold(e => throw new AssertionError(e.toString), identity)
        ).render
      assertTrue(
        strip("""{"_rift":{"flowState":{"backend":"inmemory","ttlSeconds":5}}}""") ==
          """{"_rift":{"flowState":{"ttlSeconds":5}}}""",
        strip("""{"_rift":{"flowState":{"backend":"redis","ttlSeconds":5}}}""") ==
          """{"_rift":{"flowState":{"backend":"redis","ttlSeconds":5}}}""",
        strip("""{"backend":"inmemory","_rift":{"metrics":{"backend":"inmemory"}}}""") ==
          """{"backend":"inmemory","_rift":{"metrics":{"backend":"inmemory"}}}"""
      )
    },
    test("arrayBareEntries wraps only a bare _behaviors.copy/lookup object") {
      def norm(s: String): String =
        arrayBareEntries(
          Json.parse(s).fold(e => throw new AssertionError(e.toString), identity)
        ).render
      assertTrue(
        norm("""{"_behaviors":{"copy":{"a":1},"lookup":{"b":2},"wait":{"min":1,"max":2}}}""") ==
          """{"_behaviors":{"copy":[{"a":1}],"lookup":[{"b":2}],"wait":{"min":1,"max":2}}}""",
        norm("""{"_behaviors":{"copy":[{"a":1}]}}""") == """{"_behaviors":{"copy":[{"a":1}]}}""",
        norm(
          """{"copy":{"a":1},"x":{"lookup":{"b":2}}}"""
        ) == """{"copy":{"a":1},"x":{"lookup":{"b":2}}}"""
      )
    },
    test("every corpus fixture is accounted for in the expressible/not-expressible split") {
      val documented =
        dslExpressible.keySet ++ dslExpressibleModuloVerify.keySet ++ notDslExpressible.keySet
      assertTrue(Corpus.fixtures.map(_.id).toSet == documented)
    }
  )
