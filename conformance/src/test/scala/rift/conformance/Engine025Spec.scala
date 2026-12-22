package rift.conformance

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}

import scala.jdk.OptionConverters.*

import zio.*
import zio.test.*

import rift.RiftError
import rift.json.Json
import rift.model.{Behavior, ImposterDefinition, Port, RequestField, Response}
import rift.zio.{ImposterHandle, Rift}

/** Live checks for engine behaviour rift-scala adopts at the 0.25.0 pin (rift-java 0.3.9). Same
  * lanes and `RIFT_G3_REQUIRE` guard as `Engine018Spec`/`Engine020Spec`.
  *
  * #219: since rift#1453 the engine accepts any JSON value for `allowCORS`, enables CORS by
  * JavaScript truthiness, and echoes the value verbatim in the imposter view. The view crosses
  * rift-java's decoder and then this SDK's, and a model-level test cannot show that both accept it.
  *
  * #221: from rift#1639 the admin API refuses a `behaviors` array element whose `copy`, `lookup` or
  * `shellTransform` is a list. A block read in the array spelling with a multi-entry step must go
  * out one element per entry, and the engine must accept it and run every entry.
  *
  * #222: from rift#1738 the engine ignores a `_behaviors` object beside a response-level `repeat`,
  * so a block written with one must go out as the `behaviors` array for its steps to run.
  *
  * #214: the extraction, lookup and predicate-generator keys rift.dsl gained are read by the engine
  * (rift#1326, rift#1327, both in 0.22.0): each case below gives a different answer if the engine
  * dropped the key it exercises.
  */
object Engine025Spec extends ZIOSpecDefault:

  def spec = suite("engine 0.25.0 live checks")(
    lane(
      "embedded",
      G3Require.decideEmbedded(rift.bridge.RiftConnector.isEmbeddedAvailable, G3Require.required),
      Rift.embedded
    ),
    lane("spawn", G3Require.decideSpawn(G3Require.required), Rift.spawn())
  ) @@ TestAspect.sequential

  private def lane(
      name: String,
      decision: G3Require.Decision,
      layer: ZLayer[Any, RiftError, Rift]
  ) =
    decision match
      case G3Require.Decision.Run =>
        (suite(s"$name lane")(
          (allowCorsCases ++ behaviorsArrayCases ++ repeatCases ++ dslGapCases ++ unstatedCases)*
        ) @@ TestAspect.sequential)
          .provideSomeLayerShared[Scope](layer.orDie)
      case G3Require.Decision.Skip =>
        suite(s"$name lane")(
          test("skipped: this lane is not required on this job") {
            ZIO
              .logWarning(s"engine 0.25.0 live checks skipped on the $name lane")
              .as(assertCompletes)
          }
        )
      case G3Require.Decision.Fail(reason) =>
        suite(s"$name lane")(test("required lane unavailable")(ZIO.die(new AssertionError(reason))))

  private val client = HttpClient.newHttpClient()

  private def createdFromJson(json: String): ZIO[Rift & Scope, RiftError, ImposterHandle] =
    ZIO.serviceWithZIO[Rift](r => ZIO.acquireRelease(r.createFromJson(json))(_.delete.orDie))

  private def preflight(imp: ImposterHandle): Task[HttpResponse[String]] =
    ZIO.attemptBlocking(
      client.send(
        HttpRequest
          .newBuilder(URI.create(s"http://127.0.0.1:${Port.value(imp.port)}/anything"))
          .method("OPTIONS", HttpRequest.BodyPublishers.noBody())
          .header("Origin", "http://example.test")
          .header("Access-Control-Request-Method", "GET")
          // The engine answers a preflight only when it names request headers too (Mountebank's
          // rule), so without this even allowCORS:true would send no CORS headers.
          .header("Access-Control-Request-Headers", "content-type")
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
    )

  private def allowOrigin(r: HttpResponse[String]): Option[String] =
    r.headers().firstValue("Access-Control-Allow-Origin").toScala

  private def get(imp: ImposterHandle, path: String): Task[HttpResponse[String]] =
    ZIO.attemptBlocking(
      client.send(
        HttpRequest
          .newBuilder(URI.create(s"http://127.0.0.1:${Port.value(imp.port)}$path"))
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
    )

  private def send(
      imp: ImposterHandle,
      method: String,
      path: String,
      body: String
  ): Task[HttpResponse[String]] =
    ZIO.attemptBlocking(
      client.send(
        HttpRequest
          .newBuilder(URI.create(s"http://127.0.0.1:${Port.value(imp.port)}$path"))
          .method(method, HttpRequest.BodyPublishers.ofString(body))
          .build(),
        HttpResponse.BodyHandlers.ofString()
      )
    )

  private def created(b: rift.dsl.ImposterBuilder): ZIO[Rift & Scope, RiftError, ImposterHandle] =
    ZIO.serviceWithZIO[Rift](r => ZIO.acquireRelease(r.create(b))(_.delete.orDie))

  private def dslGapCases =
    import rift.dsl.{
      GeneratorOperator,
      PredicateGenerator,
      body as bodyField,
      copyFrom,
      imposter,
      ok,
      onRequest,
      path as pathField,
      proxyTo,
      regex,
      xpathUsing
    }
    Vector(
      test("#214 regex ignoreCase and xpath ns on a copy change what the engine extracts") {
        for
          imp <- created(
            imposter("214-extract")
              .stub(
                onRequest
                  .where(pathField.matches("^/items/"))
                  .reply(
                    ok.text("id=${id}")
                      .copy(pathField, "${id}", regex("""/ITEMS/(\d+)""", ignoreCase = true))
                  )
              )
              .stub(
                onRequest
                  .where(pathField.is("/xml"))
                  .reply(
                    ok.text("x=${x}")
                      .copy(bodyField, "${x}", xpathUsing("//a:id", Map("a" -> "urn:a")))
                  )
              )
          )
          items <- get(imp, "/items/42")
          xml <- send(imp, "POST", "/xml", """<r xmlns:a="urn:a"><a:id>7</a:id></r>""")
        yield assertTrue(items.body == "id=42", xml.body == "x=7")
      },
      test("#214 lookup index and delimiter pick the row the engine looks up") {
        for
          csv <- ZIO.attemptBlocking {
            val f = java.nio.file.Files.createTempFile("rift-214-", ".csv")
            java.nio.file.Files.writeString(f, "id;name\n1;one\n2;two\n")
            f.toFile.deleteOnExit()
            f
          }.orDie
          imp <- created(
            imposter("214-lookup").stub(
              onRequest
                .where(pathField.matches("^/p/"))
                .reply(
                  ok.text("name=${row}[name]")
                    .lookup(
                      copyFrom(pathField),
                      csv.toString,
                      "id",
                      "${row}",
                      extractWith = regex("""/p/(\d+)/(\d+)"""),
                      index = Some(2),
                      delimiter = Some(";")
                    )
                )
            )
          )
          response <- get(imp, "/p/1/2")
        yield assertTrue(response.body == "name=two")
      },
      test("#214 a structured generator records a jsonpath, operator and ignore-shaped predicate") {
        for
          upstream <- created(imposter("214-upstream").stub(onRequest.reply(ok.text("up"))))
          recorder <- created(
            imposter("214-recorder").stub(
              onRequest.reply(
                proxyTo(s"http://127.0.0.1:${Port.value(upstream.port)}").proxyOnce
                  .generateBy(
                    PredicateGenerator(RequestField.Body)
                      .jsonPath("$.id")
                      .predicateOperator(GeneratorOperator.Equals),
                    PredicateGenerator(RequestField.Query).ignore(RequestField.Query, "ts")
                  )
              )
            )
          )
          proxied <- send(recorder, "POST", "/r?k=v&ts=1", """{"id":"a1","n":5}""")
          stubs <- recorder.stubs
          recorded = stubs.headOption
            .map(_.toJson.get("predicates").fold("")(_.render))
            .getOrElse("")
        yield assertTrue(
          proxied.body == "up",
          stubs.size == 2,
          recorded.contains("\"jsonpath\":{\"selector\":\"$.id\"}"),
          recorded.contains("\"equals\":{\"body\":\"a1\"}"),
          recorded.contains("\"k\":\"v\""),
          !recorded.contains("\"ts\""),
          !recorded.contains("\"n\"")
        )
      }
    )

  /** #218 — rift#1369 (engine 0.22.0+): `defaultResponse` completes what an `is` leaves unwritten.
    */
  private def unstatedCases =
    import rift.dsl.{get as onGet, imposter, ok, response, status}
    Vector(
      test("#218 an unstated response takes the defaultResponse's status and headers") {
        for
          imp <- created(
            imposter("218-merge")
              .defaultResponse(status(503).header("X-D", "1"))
              .stub(onGet("/unstated").reply(response.text("from stub")))
              .stub(onGet("/stated").reply(ok.text("stated")))
          )
          unstated <- get(imp, "/unstated")
          stated <- get(imp, "/stated")
        yield assertTrue(
          unstated.statusCode == 503,
          unstated.body == "from stub",
          unstated.headers().firstValue("X-D").toScala.contains("1"),
          stated.statusCode == 200,
          stated.body == "stated"
        )
      },
      test("#218 a read and re-post keeps the absent status absent, so the default still applies") {
        for
          first <- created(
            imposter("218-read")
              .defaultResponse(status(503).header("X-D", "1"))
              .stub(onGet("/a").reply(response.text("a")))
          )
          printed <- first.definition
          is = printed.stubs.headOption
            .flatMap(_.responses.headOption)
            .map(_.toJson)
            .flatMap(_.get("is"))
          again <- createdFromJson(printed.copy(port = None).toJson.render)
          replayed <- get(again, "/a")
        yield assertTrue(
          is.exists(_.get("statusCode").isEmpty),
          is.exists(_.get("headers").isEmpty),
          replayed.statusCode == 503,
          replayed.headers().firstValue("X-D").toScala.contains("1"),
          replayed.body == "a"
        )
      },
      test("#218 a written empty headers object keeps the default's headers out after a re-post") {
        val raw =
          """{"protocol":"http","defaultResponse":{"statusCode":202,"headers":{"X-D":"1"}},""" +
            """"stubs":[{"responses":[{"is":{"headers":{},"body":"b"}}]}]}"""
        for
          first <- createdFromJson(raw)
          printed <- first.definition
          again <- createdFromJson(printed.copy(port = None).toJson.render)
          direct <- get(first, "/x")
          replayed <- get(again, "/x")
        yield assertTrue(
          direct.headers().firstValue("X-D").isEmpty,
          replayed.headers().firstValue("X-D").isEmpty,
          replayed.statusCode == 202
        )
      }
    )

  private val copyPath =
    """{"from":"path","into":"${p}","using":{"method":"regex","selector":".+"}}"""
  private val copyMethod =
    """{"from":"method","into":"${m}","using":{"method":"regex","selector":".+"}}"""

  private def behaviorsArrayCases = Vector(
    test("a decoded multi-entry copy step in the array spelling is accepted and runs every entry") {
      val raw =
        """{"protocol":"http","stubs":[{"responses":[{"is":{"body":"${p} ${m}"},"behaviors":[{"copy":[""" +
          copyPath + "," + copyMethod + """]}]}]}]}"""
      for
        parsed <- ZIO.fromEither(Json.parse(raw)).orDieWith(e => new AssertionError(e.toString))
        definition <- ZIO
          .fromEither(ImposterDefinition.fromJson(parsed))
          .orDieWith(e => new AssertionError(e.toString))
        imp <- ZIO.serviceWithZIO[Rift](r =>
          ZIO.acquireRelease(r.create(definition))(_.delete.orDie)
        )
        response <- get(imp, "/hello")
      yield assertTrue(response.statusCode() == 200, response.body() == "/hello GET")
    }
  )

  private def decodedDefinition(raw: String): UIO[ImposterDefinition] =
    ZIO
      .fromEither(Json.parse(raw).flatMap(ImposterDefinition.fromJson))
      .orDieWith(e => new AssertionError(e.toString))

  /** Gives the stub's first response a response-level `repeat` on top of the `_behaviors` object it
    * was read with: the shape this SDK wrote beside a `_behaviors` object before #222.
    */
  private def withResponseRepeat(d: ImposterDefinition, times: Int): ImposterDefinition =
    d.copy(stubs = d.stubs.map { stub =>
      stub.copy(responses = stub.responses.zipWithIndex.map {
        case (is: Response.Is, 0) =>
          is.copy(behaviors =
            is.behaviors.copy(entries =
              is.behaviors.entries :+ Behavior.Repeat(times, responseLevel = true)
            )
          )
        case (other, _) => other
      })
    })

  private def repeatCases = Vector(
    test("a block written beside a response-level repeat runs on every repeat (behaviors array)") {
      val raw =
        """{"protocol":"http","stubs":[{"responses":[{"is":{"body":"${p}"},"_behaviors":{"copy":""" +
          copyPath + """}},{"is":{"body":"next"}}]}]}"""
      for
        decoded <- decodedDefinition(raw)
        imp <- ZIO.serviceWithZIO[Rift](r =>
          ZIO.acquireRelease(r.create(withResponseRepeat(decoded, 2)))(_.delete.orDie)
        )
        first <- get(imp, "/one")
        second <- get(imp, "/two")
        third <- get(imp, "/three")
      yield assertTrue(first.body() == "/one", second.body() == "/two", third.body() == "next")
    }
  )

  private def allowCorsCases = Vector(
    test("allowCORS \"yes\": the engine enables CORS and its echoed view decodes as allowCors") {
      for
        imp <- createdFromJson("""{"protocol":"http","allowCORS":"yes"}""")
        definition <- imp.definition
        response <- preflight(imp)
      yield assertTrue(definition.allowCors, allowOrigin(response).isDefined)
    },
    test("allowCORS 0: falsy, so the engine leaves CORS off and the view decodes as disabled") {
      for
        imp <- createdFromJson("""{"protocol":"http","allowCORS":0}""")
        definition <- imp.definition
        response <- preflight(imp)
      yield assertTrue(!definition.allowCors, allowOrigin(response).isEmpty)
    }
  )
