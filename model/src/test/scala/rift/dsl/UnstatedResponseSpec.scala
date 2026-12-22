package rift.dsl

import rift.json.Json
import rift.model.*

/** #218 — from engine 0.22.0 (rift#1369) the imposter's `defaultResponse` fills in the
  * `statusCode`, `headers` and `_mode` an `is` response leaves unwritten, and a field counts as
  * unwritten only when it is absent from the JSON. So the DSL writes no status the author did not
  * name, and a read → write keeps both an absence and a written `{}` exactly as they were.
  */
class UnstatedResponseSpec extends munit.FunSuite:

  private def parse(s: String): Json = Json.parse(s).fold(e => fail(e.toString), identity)

  private def assertJson(actual: Json, expected: String)(using munit.Location): Unit =
    val want = parse(expected)
    assert(actual.semanticEquals(want), s"\n  got:  ${actual.render}\n  want: ${want.render}")

  private def roundTrip(raw: String): Json =
    IsResponse.fromJson(parse(raw)).fold(e => fail(e.toString), _.toJson)

  test("response names no status and no headers: only the body is written"):
    assertJson(response.text("hi").buildIs.toJson, """{"body":"hi"}""")

  test("response with a header writes the header and still no status"):
    assertJson(
      response.header("X-A", "1").buildIs.toJson,
      """{"headers":{"X-A":"1"}}"""
    )

  test("a bare response writes an empty is object"):
    assertJson(response.buildIs.toJson, "{}")

  test("ok, status(n) and the named constructors still write their status"):
    assertJson(ok.text("hi").buildIs.toJson, """{"statusCode":200,"body":"hi"}""")
    assertJson(status(418).buildIs.toJson, """{"statusCode":418}""")
    assertJson(notFound.buildIs.toJson, """{"statusCode":404}""")

  test("a stub's unstated response and a defaultResponse land on the wire as written"):
    val json = imposter("merge")
      .port(4610)
      .defaultResponse(status(503).header("X-D", "1"))
      .stub(get("/a").reply(response.text("from stub")))
      .build
      .toJson
    assertJson(
      json.get("defaultResponse").getOrElse(fail("no defaultResponse")),
      """{"statusCode":503,"headers":{"X-D":"1"}}"""
    )
    val is = json
      .get("stubs")
      .collect { case Json.Arr(v) => v }
      .flatMap(_.headOption)
      .flatMap(_.get("responses"))
      .collect { case Json.Arr(v) => v }
      .flatMap(_.headOption)
      .flatMap(_.get("is"))
      .getOrElse(fail("no is"))
    assertJson(is, """{"body":"from stub"}""")

  test("read → write keeps an absent statusCode and headers absent"):
    assertJson(roundTrip("""{"body":"x"}"""), """{"body":"x"}""")

  test("read → write keeps a written empty headers object written"):
    assertJson(
      roundTrip("""{"statusCode":201,"headers":{}}"""),
      """{"statusCode":201,"headers":{}}"""
    )
    assertJson(roundTrip("""{"headers":{}}"""), """{"headers":{}}""")

  test("read → write keeps a written _mode, text included"):
    assertJson(roundTrip("""{"_mode":"text"}"""), """{"_mode":"text"}""")

  test("a written empty headers object decodes as no headers, but remembers it was written"):
    val r = IsResponse.fromJson(parse("""{"headers":{}}""")).fold(e => fail(e.toString), identity)
    assertEquals(r.headers.entries, Vector.empty)
    assert(r.emptyHeadersWritten)
    val absent = IsResponse.fromJson(parse("{}")).fold(e => fail(e.toString), identity)
    assert(!absent.emptyHeadersWritten)

  test("emptyHeadersWritten with headers present writes the headers once, as usual"):
    val r = IsResponse(headers = Headers(Vector("X-A" -> "1")), emptyHeadersWritten = true)
    assertJson(r.toJson, """{"headers":{"X-A":"1"}}""")
