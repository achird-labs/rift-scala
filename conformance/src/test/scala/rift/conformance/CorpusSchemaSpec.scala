package rift.conformance

import scala.concurrent.duration.*
import scala.jdk.CollectionConverters.*

import com.networknt.schema.{InputFormat, JsonSchema, JsonSchemaFactory, SpecVersion}
import zio.test.*

import rift.dsl.*
import rift.json.Json
import rift.model.*

/** #217 — what this SDK writes must be a document the engine reads. The engine generates its
  * imposter JSON Schema (draft 2020-12) from its own serde types and ships it in the
  * sdk-conformance archive as `schema/imposter.schema.json` (rift#1376, engine 0.22.0+);
  * `scripts/refresh-corpus.sh` vendors it beside the corpus, so it is always the pinned engine's.
  *
  * The schema is closed (`additionalProperties: false`) wherever the engine reads a fixed set of
  * keys — imposter, stub, response, behaviors, `_rift`, predicate — so a key the engine never reads
  * fails validation: a misspelled or invented key is caught here rather than as a 400 from a live
  * engine. Maps keyed by user data (operator values, headers, `ns`) are open, as on the wire.
  *
  * The model's key sets stay hand-written (the model module has no schema at run time); the drift
  * checks below hold them to the schema instead, the way rift-java's `SchemaConformanceTest` does.
  */
object CorpusSchemaSpec extends ZIOSpecDefault:

  private lazy val schemaText: String =
    val in = getClass.getResourceAsStream("/corpus/schema/imposter.schema.json")
    if in == null then
      throw IllegalStateException(
        "corpus/schema/imposter.schema.json is missing: every sdk-conformance archive from engine " +
          "0.22.0 carries it, so scripts/refresh-corpus.sh did not vendor it"
      )
    try new String(in.readAllBytes(), "UTF-8")
    finally in.close()

  private lazy val compiled: JsonSchema =
    JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012).getSchema(schemaText)

  private lazy val document: Json =
    Json.parse(schemaText).fold(e => throw IllegalStateException(s"schema: $e"), identity)

  /** Every violation, each prefixed with the instance path it is at; empty when valid. */
  private def violations(json: Json): List[String] =
    compiled
      .validate(json.render, InputFormat.JSON)
      .asScala
      .map(m => s"${m.getInstanceLocation}: ${m.getMessage}")
      .toList
      .sorted

  /** The property names `definition` declares (`""` is the root object). */
  private def properties(definition: String): Set[String] =
    val node =
      if definition.isEmpty then Some(document)
      else document.get("$defs").flatMap(_.get(definition))
    node.flatMap(_.get("properties")) match
      case Some(Json.Obj(fields)) => fields.map(_._1).toSet
      case _ =>
        throw IllegalStateException(s"the schema declares no properties for '$definition'")

  private val predicateOperators =
    Set(
      "equals",
      "deepEquals",
      "contains",
      "startsWith",
      "endsWith",
      "matches",
      "exists",
      "not",
      "or",
      "and",
      "inject"
    )

  /** Model key set → the schema definition that object is checked against. A modeled key the schema
    * lacks is one the engine refuses; the converse is fine, since an unmodeled key rides through
    * `extra` verbatim.
    */
  private val modeledKeySets: Vector[(String, Set[String], String)] = Vector(
    ("ImposterDefinition", ImposterDefinition.modeledKeys, ""),
    ("Stub", Stub.modeledKeys, "Stub"),
    ("IsResponse", IsResponse.modeledKeys, "IsResponse"),
    ("ProxyResponse", ProxyResponse.modeledKeys, "ProxyResponse"),
    ("RiftConfig", RiftConfig.knownKeys, "RiftConfig"),
    ("FlowStateConfig", FlowStateConfig.knownKeys, "RiftFlowStateConfig"),
    ("RiftResponseExt", RiftResponseExt.knownKeys, "RiftResponseExtension"),
    ("Behaviors", Behaviors.knownKeys, "ResponseBehaviors"),
    // The array spelling: one element per step, and `repeat` belongs to the block, not a step.
    ("Behaviors (array element)", Behaviors.knownKeys - "repeat", "BehaviorElement")
  )

  /** The DSL surfaces no corpus fixture exercises: #211's keyCaseSensitive, #214's extraction
    * options, lookup index/delimiter, the wait script and structured predicate generators.
    */
  private def dslSurfaceSample: ImposterDefinition =
    imposter("schema sample")
      .port(4599)
      .stub(get("/kcs").keyCaseSensitive(true).reply(ok.text("kcs")))
      .stub(
        get("/copy").reply(
          ok.text("${a} ${b}")
            .copy(path, "${a}", regex("(\\d+)", ignoreCase = true, multiline = true))
            .copy(body, "${b}", xpathUsing("//a:id", Map("a" -> "urn:a")))
            .lookup(
              copyFrom(path),
              "data/p.csv",
              "id",
              "${row}",
              index = Some(1),
              delimiter = Some(";")
            )
            .afterScript("function(){ return 1; }")
        )
      )
      .stub(
        get("/proxy").reply(
          proxyTo("http://origin.invalid").generateBy(
            PredicateGenerator(RequestField.Path, RequestField.Body, RequestField.Query)
              .caseSensitive(true)
              .jsonPath("$.id")
              .ignore(RequestField.Query, "ts")
          )
        )
      )
      .build

  def spec =
    suite("schema — DSL and codec output against the engine's imposter JSON Schema (#217)")(
      suite("the DSL writes only what the engine reads")(
        (CorpusG2Spec.dslExpressible ++ CorpusG2Spec.dslExpressibleModuloVerify).toVector
          .sortBy(_._1)
          .map { case (id, built) =>
            test(s"$id, as the DSL builds it, validates") {
              assertTrue(violations(built.toJson) == Nil)
            }
          } :+ test("the DSL surfaces no fixture covers validate") {
          assertTrue(violations(dslSurfaceSample.toJson) == Nil)
        }*
      ),
      suite("the codec writes only what the engine reads")(
        Corpus.fixtures.map { fixture =>
          test(s"${fixture.id}, decoded and re-encoded, validates") {
            val written = ImposterDefinition.fromJson(Corpus.imposterJson(fixture)).map(_.toJson)
            assertTrue(written.map(violations) == Right(Nil))
          }
        }*
      ),
      suite("the model's key sets are keys the engine reads")(
        modeledKeySets.map { case (name, keys, definition) =>
          test(s"$name") {
            assertTrue(keys.diff(properties(definition)).isEmpty)
          }
        } :+ test("predicate parameters are exactly the schema's non-operator Predicate keys") {
          // Both directions here: an unreserved parameter is read as a second operator and refused.
          // A key in neither set is likely a new engine operator: add it to `predicateOperators`.
          val nonOperators = properties("Predicate").diff(predicateOperators)
          assertTrue(
            Predicate.paramKeys == nonOperators
          ) ?? s"schema non-operator keys: $nonOperators"
        }*
      ),
      test("the gate refuses a key the engine never reads") {
        val stray = Json.obj(
          "port" -> Json.Num(4600),
          "protocol" -> Json.Str("http"),
          "stubs" -> Json.Arr(Vector(Json.obj("responsez" -> Json.Arr(Vector.empty))))
        )
        assertTrue(violations(stray).exists(_.contains("responsez")))
      }
    )
