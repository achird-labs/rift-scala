package rift.conformance

import java.lang.reflect.Modifier

import munit.FunSuite

/** Every facade handle exposes the same operations (#212). `FacadeParitySpec` gates the bridge
  * against rift-java, and `ParitySpec`'s reflection covers only the three `Rift` entry points, so a
  * bridge operation that one facade's handle forgot was invisible to CI. This compares the public
  * member names of the zio, cats and pure handles role by role: each backend must declare every
  * operation any other backend declares, except the extras listed in `allowed`.
  */
class HandleParitySpec extends FunSuite:

  private enum Backend:
    case Zio, Cats, Pure

  /** Operations, as `name(params)`, that one backend declares and the others legitimately do not.
    */
  private val allowed: Map[Backend, Set[String]] = Map(
    // ZStream request tails. cats has no stream type (fs2 builds its tail on recordedPage /
    // recordedSince), and pure has no effect system to poll with.
    Backend.Zio -> Set(
      "requests()",
      "requests(Duration)",
      "requests(Duration,Seq)",
      "requestEvents(Duration,Seq)"
    ),
    // `private[pure] val connector` compiles to a public accessor; it is not API. `close()` is pure's
    // recording release; zio and cats release a recording with its Scope / Resource.
    Backend.Pure -> Set("connector()", "close()")
  )

  /** Operations a backend does not declare because another of its own signatures takes the same
    * call: pure's one varargs `clearRecorded(filters*)` is also its no-filter form.
    */
  private val coveredBySibling: Map[Backend, Set[String]] = Map(
    Backend.Pure -> Set("clearRecorded()")
  )

  /** `bridgeOnly`: bridge operations no facade exposes for this role, by name, each with a reason.
    */
  private final case class Role(
      name: String,
      bridge: String,
      classes: Map[Backend, String],
      bridgeOnly: Set[String] = Set.empty
  )

  private val roles = Vector(
    Role(
      "imposter handle",
      "rift.bridge.ImposterConnector",
      Map(
        Backend.Zio -> "rift.zio.ImposterHandle",
        Backend.Cats -> "rift.cats.ImposterHandle",
        Backend.Pure -> "rift.pure.Imposter"
      ),
      // `private[bridge]` access to the raw rift-java imposter; compiles to a public accessor
      bridgeOnly = Set("jImposter")
    ),
    Role(
      "space handle",
      "rift.bridge.SpaceHandle",
      Map(
        Backend.Zio -> "rift.zio.SpaceHandle",
        Backend.Cats -> "rift.cats.SpaceHandle",
        Backend.Pure -> "rift.pure.SpaceHandle"
      )
    ),
    Role(
      "scenarios",
      "rift.bridge.ScenariosHandle",
      Map(
        Backend.Zio -> "rift.zio.Scenarios",
        Backend.Cats -> "rift.cats.Scenarios",
        Backend.Pure -> "rift.pure.Scenarios"
      )
    ),
    Role(
      "flow state",
      "rift.bridge.FlowStateHandle",
      Map(
        Backend.Zio -> "rift.zio.FlowStateHandle",
        Backend.Cats -> "rift.cats.FlowStateHandle",
        Backend.Pure -> "rift.pure.FlowStateHandle"
      )
    ),
    Role(
      "stub ref",
      "rift.bridge.StubHandle",
      Map(
        Backend.Zio -> "rift.zio.StubRef",
        Backend.Cats -> "rift.cats.StubRef",
        Backend.Pure -> "rift.pure.StubRef"
      )
    ),
    Role(
      "recording",
      "rift.bridge.RecordingConnector",
      Map(
        Backend.Zio -> "rift.zio.RecordingHandle",
        Backend.Cats -> "rift.cats.RecordingHandle",
        Backend.Pure -> "rift.pure.Recording"
      ),
      // zio and cats close a recording by releasing its Scope / Resource, not by a member
      bridgeOnly = Set("close")
    )
  )

  /** Public instance members declared by the class itself, as `name(params)` with simple parameter
    * class names and no return type, so a missing overload is a gap too: the per-flow
    * `setState(name, state, flowId)` beside the flowless one, or `addStub(Stub)` beside
    * `addStub(StubBuilder)`. Collection parameters read as `Seq` because the backends differ only
    * in their collection type (`Chunk`, `Vector`, varargs). Compiler-generated names (default
    * arguments, accessors for nested state) all carry a `$`.
    */
  private def operations(className: String): Set[String] =
    Class
      .forName(className)
      .getDeclaredMethods
      .filter(m => Modifier.isPublic(m.getModifiers) && !Modifier.isStatic(m.getModifiers))
      .filterNot(_.getName.contains("$"))
      .map(m => s"${m.getName}(${m.getParameterTypes.map(paramType).mkString(",")})")
      .toSet

  private val collections = Set("Chunk", "Vector", "Seq")

  private def paramType(c: Class[?]): String =
    if collections(c.getSimpleName) then "Seq" else c.getSimpleName

  roles.foreach { role =>
    test(s"every backend's ${role.name} declares the same operations"):
      val declared = role.classes.map((b, c) => b -> operations(c))
      val union = declared.values.flatten.toSet
      val missing = declared.toVector.flatMap { (backend, ops) =>
        val othersExtras = allowed.collect { case (b, extra) if b != backend => extra }.flatten
        val gaps = union -- ops -- othersExtras -- coveredBySibling.getOrElse(backend, Set.empty)
        gaps.toVector.sorted.map(op => s"$backend lacks `$op`")
      }
      assertEquals(missing.sorted, Vector.empty, s"${role.name}: ${missing.mkString("; ")}")
  }

  private def names(className: String): Set[String] =
    operations(className).map(_.takeWhile(_ != '('))

  /** By name only: the bridge's shapes differ from the facades' (`addStub(Stub)` against
    * `addStub(StubBuilder)`), so this catches an operation no facade has at all, and the
    * signature-level check above catches an overload one facade lacks. An overload every facade
    * lacks passes both.
    */
  roles.foreach { role =>
    test(s"every bridge ${role.name} operation is reachable by name on every backend"):
      val bridge = names(role.bridge) -- role.bridgeOnly
      val missing = role.classes.toVector.flatMap { (backend, c) =>
        (bridge -- names(c)).toVector.sorted.map(op => s"$backend lacks `$op`")
      }
      assertEquals(missing.sorted, Vector.empty, s"${role.name}: ${missing.mkString("; ")}")
  }

  test("the allowlist names only operations its backend really declares"):
    val stale = for
      (backend, extras) <- allowed.toVector
      op <- extras.toVector
      if !roles.exists(r => operations(r.classes(backend)).contains(op))
    yield s"$backend `$op`"
    assertEquals(stale, Vector.empty)

  test("every bridgeOnly entry is one the bridge declares and some backend lacks"):
    val stale = for
      role <- roles
      op <- role.bridgeOnly.toVector
      if !names(role.bridge).contains(op) || role.classes.values.forall(c => names(c).contains(op))
    yield s"${role.name} `$op`"
    assertEquals(stale, Vector.empty)

  test("a covered-by-sibling entry is one its backend really leaves undeclared"):
    val stale = for
      (backend, covered) <- coveredBySibling.toVector
      op <- covered.toVector
      if roles.exists(r => operations(r.classes(backend)).contains(op))
    yield s"$backend `$op`"
    assertEquals(stale, Vector.empty)
