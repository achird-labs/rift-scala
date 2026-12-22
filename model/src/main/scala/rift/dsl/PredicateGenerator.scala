package rift.dsl

import java.util.Locale

import rift.json.Json
import rift.model.{PredicateSelector, RequestField}

/** The operator a predicate generator records its predicates with (`predicateOperator`). Unset, the
  * engine records `deepEquals` for a whole field and `equals` for one with keys left out.
  */
enum GeneratorOperator(private[dsl] val wire: String):
  case Equals extends GeneratorOperator("equals")
  case DeepEquals extends GeneratorOperator("deepEquals")
  case Contains extends GeneratorOperator("contains")
  case StartsWith extends GeneratorOperator("startsWith")
  case EndsWith extends GeneratorOperator("endsWith")
  case Matches extends GeneratorOperator("matches")
  case Exists extends GeneratorOperator("exists")

/** One structured `predicateGenerators` entry for [[ProxyResponseBuilder.generateBy]]: the request
  * fields a recording matches on, plus the knobs the plain `generateBy(fields*)` shortcut does not
  * expose. Each key is written only when set.
  *
  * `jsonPath`/`xpath` and `ignore` need engine >= 0.22.0 (rift#1327); an older engine ignores them
  * and records the whole field. Recordings made with `except` match again only from 0.22.0
  * (rift#1329). A selector needs [[RequestField.Body]] among the matched fields, and `ignore` a
  * field that is matched: the engine reads neither for an unmatched field, so the builder refuses
  * them. A generator the engine runs as a script (`inject`) is written raw with
  * [[ProxyResponseBuilder.predicateGenerator]].
  */
final class PredicateGenerator private (
    private val fields: Vector[RequestField],
    private val caseSensitiveValue: Option[Boolean],
    private val selectorValue: Option[PredicateSelector],
    private val ignoreValue: Vector[(RequestField, Vector[String])],
    private val operatorValue: Option[GeneratorOperator],
    private val exceptValue: Option[String]
):
  private def withState(
      caseSensitiveValue: Option[Boolean] = this.caseSensitiveValue,
      selectorValue: Option[PredicateSelector] = this.selectorValue,
      ignoreValue: Vector[(RequestField, Vector[String])] = this.ignoreValue,
      operatorValue: Option[GeneratorOperator] = this.operatorValue,
      exceptValue: Option[String] = this.exceptValue
  ): PredicateGenerator =
    new PredicateGenerator(
      fields,
      caseSensitiveValue,
      selectorValue,
      ignoreValue,
      operatorValue,
      exceptValue
    )

  /** `caseSensitive`, copied onto every recorded predicate. Unset, the predicates keep the
    * predicate default (`false`).
    */
  def caseSensitive(value: Boolean): PredicateGenerator =
    withState(caseSensitiveValue = Some(value))

  /** Records only the part of a JSON body `selector` selects, as a predicate carrying the same
    * selector, so a replay matches on that value alone. Replaces an [[xpath]] selector.
    */
  def jsonPath(selector: String): PredicateGenerator =
    requireBody()
    withState(selectorValue = Some(PredicateSelector.JsonPath(requireSelector(selector))))

  /** The XPath counterpart of [[jsonPath]], with the `ns` map (prefix to URI) for the prefixes
    * `selector` uses. Replaces a [[jsonPath]] selector.
    */
  def xpath(selector: String, ns: Map[String, String] = Map.empty): PredicateGenerator =
    requireBody()
    withState(selectorValue = Some(PredicateSelector.XPath(requireSelector(selector), ns)))

  /** Leaves the named keys of `field` out of the recorded predicate, so requests that differ only
    * in them are one recording. Only keyed fields take it: [[RequestField.Query]] and
    * [[RequestField.Headers]]. Repeated calls for one field add to its names.
    *
    * Header names are written in the engine's Title-Case form (`x-request-id` becomes
    * `X-Request-Id`): the engine stores request headers that way and compares the names exactly.
    */
  def ignore(field: RequestField, names: String*): PredicateGenerator =
    require(
      field == RequestField.Query || field == RequestField.Headers,
      s"ignore applies to Query and Headers, not $field"
    )
    require(fields.contains(field), s"ignore($field) needs $field among the matched fields")
    require(names.nonEmpty, s"ignore needs at least one $field name")
    require(names.forall(_.trim.nonEmpty), s"an ignored $field name must not be blank")
    val written = names.toVector.map(n => if field == RequestField.Headers then headerKey(n) else n)
    val next = ignoreValue.indexWhere(_._1 == field) match
      case -1 => ignoreValue :+ (field -> written.distinct)
      case i =>
        val (_, existing) = ignoreValue(i)
        ignoreValue.updated(i, field -> (existing ++ written).distinct)
    withState(ignoreValue = next)

  def predicateOperator(op: GeneratorOperator): PredicateGenerator =
    withState(operatorValue = Some(op))

  /** The `except` regex copied onto every recorded predicate. */
  def except(regex: String): PredicateGenerator = withState(exceptValue = Some(regex))

  private[dsl] def toJson: Json =
    val matches = Json.Obj(fields.map(f => f.wireName -> Json.Bool(true)))
    val selector = selectorValue.map:
      case s: PredicateSelector.JsonPath => "jsonpath" -> s.toJson
      case s: PredicateSelector.XPath => "xpath" -> s.toJson
    val ignore =
      Option.when(ignoreValue.nonEmpty)(
        "ignore" -> Json.Obj(
          ignoreValue.map((f, names) => f.wireName -> Json.Arr(names.map(Json.Str(_))))
        )
      )
    Json.Obj(
      Vector("matches" -> matches) ++
        caseSensitiveValue.map(v => "caseSensitive" -> Json.Bool(v)) ++
        operatorValue.map(op => "predicateOperator" -> Json.Str(op.wire)) ++
        exceptValue.map(e => "except" -> Json.Str(e)) ++
        selector ++
        ignore
    )

  private def requireBody(): Unit =
    require(
      fields.contains(RequestField.Body),
      "a jsonPath/xpath selector applies to the body: match on RequestField.Body"
    )

  private def requireSelector(selector: String): String =
    require(selector.trim.nonEmpty, "a predicate generator selector must not be blank")
    selector

  private def headerKey(name: String): String =
    name.toLowerCase(Locale.ROOT).split("-", -1).map(_.capitalize).mkString("-")

object PredicateGenerator:
  /** A generator matching on `fields`. At least one is required: a generator that matches no field
    * records a stub that matches every request.
    */
  def apply(fields: RequestField*): PredicateGenerator =
    require(fields.nonEmpty, "a predicate generator needs at least one field to match on")
    new PredicateGenerator(fields.toVector.distinct, None, None, Vector.empty, None, None)
