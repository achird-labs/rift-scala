package rift.dsl

import rift.json.Json
import rift.model.*

/** Proxy, TCP fault, raw inject, and rift-script response kinds — the non-`is` members of
  * `rift.model.Response` (DESIGN.md §5.1.3).
  */
final class ProxyResponseBuilder private[dsl] (
    private val to: String,
    private val modeValue: ProxyMode = ProxyMode.ProxyAlways,
    private val generatorsValue: Vector[Json] = Vector.empty,
    private val addWaitValue: Boolean = false,
    private val injectHeadersValue: Vector[(String, String)] = Vector.empty,
    private val decorateValue: Option[String] = None,
    private val rewriteValue: Option[PathRewrite] = None,
    protected val behaviorsValue: Behaviors = Behaviors.empty
) extends ResponseBuilder
    with BehaviorChain[ProxyResponseBuilder]:
  private def withState(
      modeValue: ProxyMode = this.modeValue,
      generatorsValue: Vector[Json] = this.generatorsValue,
      addWaitValue: Boolean = this.addWaitValue,
      injectHeadersValue: Vector[(String, String)] = this.injectHeadersValue,
      decorateValue: Option[String] = this.decorateValue,
      rewriteValue: Option[PathRewrite] = this.rewriteValue,
      behaviorsValue: Behaviors = this.behaviorsValue
  ): ProxyResponseBuilder =
    new ProxyResponseBuilder(
      to,
      modeValue,
      generatorsValue,
      addWaitValue,
      injectHeadersValue,
      decorateValue,
      rewriteValue,
      behaviorsValue
    )

  protected def withBehaviors(behaviors: Behaviors): ProxyResponseBuilder =
    withState(behaviorsValue = behaviors)

  def proxyOnce: ProxyResponseBuilder = withState(modeValue = ProxyMode.ProxyOnce)
  def proxyAlways: ProxyResponseBuilder = withState(modeValue = ProxyMode.ProxyAlways)
  def proxyTransparent: ProxyResponseBuilder = withState(modeValue = ProxyMode.ProxyTransparent)

  /** One `{"matches":{field:true}}` generator per field. Like every `generateBy` and
    * [[predicateGenerator]] call, it appends to the generators already set.
    */
  def generateBy(fields: RequestField*): ProxyResponseBuilder =
    withState(generatorsValue = generatorsValue ++ fields.map(_.toGeneratorJson))

  /** Structured generators — selectors, `ignore`, `predicateOperator`, `except` — appended in
    * order. See [[PredicateGenerator]] for which keys the engine reads.
    */
  def generateBy(generator: PredicateGenerator, more: PredicateGenerator*): ProxyResponseBuilder =
    withState(generatorsValue = generatorsValue ++ (generator +: more).map(_.toJson))

  /** Appends a generator written as raw JSON, for a shape the typed builders do not author, such as
    * an `inject` generator the engine runs as a script (needs its injection support).
    */
  def predicateGenerator(raw: Json): ProxyResponseBuilder =
    require(
      raw.isInstanceOf[Json.Obj],
      s"a predicate generator is a JSON object, got ${raw.render}"
    )
    withState(generatorsValue = generatorsValue :+ raw)

  /** Records the observed upstream latency as a `wait` behavior on each *recorded* stub. Distinct
    * from [[after]], which delays this proxy response itself.
    */
  def addWaitBehavior: ProxyResponseBuilder = withState(addWaitValue = true)

  /** Adds a header to the request sent upstream (not to the recorded stub's response). */
  def injectHeader(name: String, value: String): ProxyResponseBuilder =
    withState(injectHeadersValue = injectHeadersValue :+ (requireHeaderName(name) -> value))

  /** Attaches a `decorate` behavior to each *recorded* stub. Distinct from [[decorate]], which runs
    * on this proxy response itself (engine ≥ 0.18.0), before it is recorded.
    */
  def decorateWith(js: String): ProxyResponseBuilder = withState(decorateValue = Some(js))

  /** Rewrites the recorded stub's path, e.g. `rewritePath("^/api", "/v2")`. */
  def rewritePath(from: String, to: String): ProxyResponseBuilder =
    withState(rewriteValue = Some(PathRewrite(from, to)))

  def build: Response =
    Response.Proxy(
      ProxyResponse(
        to,
        modeValue,
        generatorsValue,
        addWaitValue,
        injectHeadersValue,
        decorateValue,
        rewriteValue
      ),
      behaviorsValue
    )

def proxyTo(url: String): ProxyResponseBuilder = new ProxyResponseBuilder(url)

/** A TCP fault response. Only `repeat` runs on a fault (engine ≥ 0.18.0; an older engine drops it,
  * and rift-java refuses the imposter there), so that is the one behavior offered.
  */
final class FaultResponseBuilder private[dsl] (
    kind: TcpFaultKind,
    behaviorsValue: Behaviors = Behaviors.empty
) extends ResponseBuilder:
  /** Serves this fault `times` times before moving to the stub's next response. */
  def repeat(times: Int): FaultResponseBuilder =
    new FaultResponseBuilder(kind, Behaviors.of(Behavior.Repeat(times, responseLevel = false)))

  def build: Response = Response.Fault(kind, behaviorsValue)

def fault(kind: TcpFaultKind): FaultResponseBuilder = new FaultResponseBuilder(kind)

/** A Mountebank `inject` response. The engine runs behaviors on the response the function returns
  * (engine ≥ 0.18.0; a function that throws runs none of them).
  */
final class InjectResponseBuilder private[dsl] (
    scriptBody: String,
    protected val behaviorsValue: Behaviors = Behaviors.empty
) extends ResponseBuilder
    with BehaviorChain[InjectResponseBuilder]:
  protected def withBehaviors(behaviors: Behaviors): InjectResponseBuilder =
    new InjectResponseBuilder(scriptBody, behaviors)

  def build: Response = Response.Inject(scriptBody, behaviorsValue)

def inject(scriptBody: String): InjectResponseBuilder = new InjectResponseBuilder(scriptBody)

/** A `_rift`-only scripted response. Only `repeat` runs on it (engine ≥ 0.18.0), so that is the one
  * behavior offered.
  */
final class ScriptResponseBuilder private[dsl] (
    source: ScriptSource,
    behaviorsValue: Behaviors = Behaviors.empty
) extends ResponseBuilder:
  /** Serves this response `times` times before moving to the stub's next response. */
  def repeat(times: Int): ScriptResponseBuilder =
    new ScriptResponseBuilder(source, Behaviors.of(Behavior.Repeat(times, responseLevel = false)))

  def build: Response = Response.RiftScript(RiftResponseExt(script = Some(source)), behaviorsValue)

def script(source: ScriptSource): ScriptResponseBuilder = new ScriptResponseBuilder(source)

/** Script sources for `_rift` scripts. Every factory names its engine, so
  * `_rift.scriptEngine.defaultEngine` never decides a script built here — only an engine-less one
  * read from raw JSON (see [[rift.model.ScriptSource]]).
  */
object Script:
  def rhai(code: String): ScriptSource = ScriptSource.Inline(Some(ScriptEngine.Rhai), code)
  def rhaiFile(path: String): ScriptSource = ScriptSource.File(Some(ScriptEngine.Rhai), path)
  def javascript(code: String): ScriptSource =
    ScriptSource.Inline(Some(ScriptEngine.JavaScript), code)
  def javascriptFile(path: String): ScriptSource =
    ScriptSource.File(Some(ScriptEngine.JavaScript), path)
  def ref(name: String): ScriptSource = ScriptSource.Ref(name)
