package rift.dsl

import rift.json.Json
import rift.model.*

/** #214 — the DSL surfaces rift-java has and rift.dsl lacked: regex `options` and xpath `ns` on an
  * extraction, `lookup`'s `extractWith`/`index`/`delimiter`, the bare-string wait script, and
  * structured predicate generators. Every expectation is the literal wire the engine reads.
  */
class DslGapsSpec extends munit.FunSuite:

  private def parse(s: String): Json = Json.parse(s).fold(e => fail(e.toString), identity)

  private def behaviors(r: ResponseBuilder): Json =
    r.build.asInstanceOf[Response.Is].toJson.get("_behaviors").getOrElse(fail("no _behaviors"))

  private def generators(p: ProxyResponseBuilder): Json =
    p.build
      .asInstanceOf[Response.Proxy]
      .proxy
      .toJson
      .get("predicateGenerators")
      .getOrElse(fail("no predicateGenerators"))

  private def assertJson(actual: Json, expected: String)(using munit.Location): Unit =
    val want = parse(expected)
    assert(actual.semanticEquals(want), s"\n  got:  ${actual.render}\n  want: ${want.render}")

  // ── extraction (copy `using`) ──────────────────────────────────────────────────────────────

  test("regex with ignoreCase writes options with both flags"):
    assertJson(
      behaviors(ok.copy(path, "${x}", regex("(\\d+)", ignoreCase = true))),
      """{"copy":[{"from":"path","into":"${x}","using":
          {"method":"regex","selector":"(\\d+)","options":{"ignoreCase":true,"multiline":false}}}]}"""
    )

  test("regex with multiline only writes options too"):
    assertJson(
      behaviors(ok.copy(body, "${x}", regex("^a", multiline = true))),
      """{"copy":[{"from":"body","into":"${x}","using":
          {"method":"regex","selector":"^a","options":{"ignoreCase":false,"multiline":true}}}]}"""
    )

  test("a plain regex writes no options key"):
    assertJson(
      behaviors(ok.copy(path, "${x}", regex(".+"))),
      """{"copy":[{"from":"path","into":"${x}","using":{"method":"regex","selector":".+"}}]}"""
    )

  test("xpathUsing with namespaces writes them as ns; without, no ns key"):
    assertJson(
      behaviors(ok.copy(body, "${x}", xpathUsing("//a:id", Map("a" -> "urn:a")))),
      """{"copy":[{"from":"body","into":"${x}","using":
          {"method":"xpath","selector":"//a:id","ns":{"a":"urn:a"}}}]}"""
    )
    assertJson(
      behaviors(ok.copy(body, "${x}", xpathUsing("//id"))),
      """{"copy":[{"from":"body","into":"${x}","using":{"method":"xpath","selector":"//id"}}]}"""
    )

  // ── lookup ─────────────────────────────────────────────────────────────────────────────────

  test("lookup defaults: regex .+ key, no index, no delimiter"):
    assertJson(
      behaviors(ok.lookup(copyFrom(path), "data/p.csv", "id", "${row}")),
      """{"lookup":[{"key":{"from":"path","using":{"method":"regex","selector":".+"}},
          "fromDataSource":{"csv":{"path":"data/p.csv","keyColumn":"id"}},"into":"${row}"}]}"""
    )

  test("lookup extractWith replaces the key's using"):
    assertJson(
      behaviors(
        ok.lookup(copyFrom(path), "p.csv", "id", "${row}", extractWith = regex("/catalog/(\\d+)"))
      ),
      """{"lookup":[{"key":{"from":"path","using":{"method":"regex","selector":"/catalog/(\\d+)"}},
          "fromDataSource":{"csv":{"path":"p.csv","keyColumn":"id"}},"into":"${row}"}]}"""
    )

  test("lookup index is written under key, delimiter under csv, each only when set"):
    assertJson(
      behaviors(
        ok.lookup(
          copyFrom(header("X-Id")),
          "p.csv",
          "id",
          "${row}",
          extractWith = jsonPathUsing("$.ids[*]"),
          index = Some(1),
          delimiter = Some(";")
        )
      ),
      """{"lookup":[{"key":{"from":{"headers":"X-Id"},"using":{"method":"jsonpath","selector":"$.ids[*]"},
          "index":1},"fromDataSource":{"csv":{"path":"p.csv","keyColumn":"id","delimiter":";"}},
          "into":"${row}"}]}"""
    )

  test("lookup index 0 is written, not dropped as a default"):
    val json = behaviors(ok.lookup(copyFrom(path), "p.csv", "id", "${r}", index = Some(0)))
    val entry = json.get("lookup") match
      case Some(Json.Arr(Vector(e))) => e
      case other => fail(s"expected one lookup entry, got $other")
    assertEquals(entry.get("key", "index"), Some(Json.Num(BigDecimal(0))))

  test("lookup refuses a negative index and an empty delimiter"):
    intercept[IllegalArgumentException](
      ok.lookup(copyFrom(path), "p.csv", "id", "${r}", index = Some(-1))
    )
    intercept[IllegalArgumentException](
      ok.lookup(copyFrom(path), "p.csv", "id", "${r}", delimiter = Some(""))
    )

  // ── wait script ────────────────────────────────────────────────────────────────────────────

  test("afterScript writes the bare-string wait, not the {inject} object"):
    assertJson(
      behaviors(ok.afterScript("function(){ return 400; }")),
      """{"wait":"function(){ return 400; }"}"""
    )

  test("afterScript then after: the later wait wins, as for the other waits"):
    import scala.concurrent.duration.*
    assertJson(
      behaviors(ok.afterScript("function(){ return 1; }").after(5.millis)),
      """{"wait":5}"""
    )

  // ── predicate generators ───────────────────────────────────────────────────────────────────

  test("generateBy(fields*) still writes one {matches:{f:true}} per field, byte for byte"):
    assertEquals(
      generators(proxyTo("http://o").generateBy(RequestField.Method, RequestField.Path)).render,
      """[{"matches":{"method":true}},{"matches":{"path":true}}]"""
    )

  test("a bare PredicateGenerator writes only matches"):
    assertJson(
      generators(
        proxyTo("http://o").generateBy(PredicateGenerator(RequestField.Path, RequestField.Body))
      ),
      """[{"matches":{"path":true,"body":true}}]"""
    )

  test("every PredicateGenerator knob writes exactly its key"):
    val g = PredicateGenerator(RequestField.Body)
      .caseSensitive(true)
      .predicateOperator(GeneratorOperator.Contains)
      .except("\\s+")
      .jsonPath("$.id")
    assertJson(
      generators(proxyTo("http://o").generateBy(g)),
      """[{"matches":{"body":true},"caseSensitive":true,"predicateOperator":"contains",
           "except":"\\s+","jsonpath":{"selector":"$.id"}}]"""
    )

  test("xpath replaces jsonPath and carries ns"):
    val g =
      PredicateGenerator(RequestField.Body).jsonPath("$.id").xpath("//a:id", Map("a" -> "urn:a"))
    assertJson(
      generators(proxyTo("http://o").generateBy(g)),
      """[{"matches":{"body":true},"xpath":{"selector":"//a:id","ns":{"a":"urn:a"}}}]"""
    )

  test("ignore groups names per field, Title-Cases header names, and accumulates"):
    val g = PredicateGenerator(RequestField.Query, RequestField.Headers)
      .ignore(RequestField.Headers, "x-request-id")
      .ignore(RequestField.Query, "ts", "nonce")
      .ignore(RequestField.Headers, "DATE", "X-Request-Id")
    assertJson(
      generators(proxyTo("http://o").generateBy(g)),
      """[{"matches":{"query":true,"headers":true},
           "ignore":{"headers":["X-Request-Id","Date"],"query":["ts","nonce"]}}]"""
    )

  test("ignore refuses an unkeyed field, no names, and a blank name"):
    val g = PredicateGenerator(RequestField.Path, RequestField.Query)
    intercept[IllegalArgumentException](g.ignore(RequestField.Path, "x"))
    intercept[IllegalArgumentException](g.ignore(RequestField.Query))
    intercept[IllegalArgumentException](g.ignore(RequestField.Query, " "))

  test("a selector needs the body matched, and ignore a matched field"):
    intercept[IllegalArgumentException](PredicateGenerator(RequestField.Path).jsonPath("$.id"))
    intercept[IllegalArgumentException](PredicateGenerator(RequestField.Path).xpath("//id"))
    intercept[IllegalArgumentException](
      PredicateGenerator(RequestField.Path).ignore(RequestField.Query, "ts")
    )

  test("a generator needs a field, and a selector must not be blank"):
    intercept[IllegalArgumentException](PredicateGenerator())
    intercept[IllegalArgumentException](PredicateGenerator(RequestField.Body).jsonPath(" "))
    intercept[IllegalArgumentException](PredicateGenerator(RequestField.Body).xpath(""))

  test("every GeneratorOperator writes the engine's operator name"):
    assertEquals(
      GeneratorOperator.values.toVector.map(_.wire),
      Vector("equals", "deepEquals", "contains", "startsWith", "endsWith", "matches", "exists")
    )

  test("generateBy, structured generators and raw generators append in call order"):
    val raw = Json.Obj(Vector("inject" -> Json.Str("function (config) { return []; }")))
    assertJson(
      generators(
        proxyTo("http://o")
          .generateBy(RequestField.Method)
          .generateBy(PredicateGenerator(RequestField.Path).caseSensitive(false))
          .predicateGenerator(raw)
      ),
      """[{"matches":{"method":true}},{"matches":{"path":true},"caseSensitive":false},
          {"inject":"function (config) { return []; }"}]"""
    )

  test("predicateGenerator refuses a value that is not a JSON object"):
    intercept[IllegalArgumentException](proxyTo("http://o").predicateGenerator(Json.Str("x")))
