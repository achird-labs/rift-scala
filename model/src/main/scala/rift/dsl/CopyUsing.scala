package rift.dsl

import rift.json.Json

/** The extraction method for a `.copy(from, into, extractWith)` or `.lookup(..., extractWith)`
  * behavior — Mountebank's `using` object: `{method, selector}`, plus `options` on a regex and `ns`
  * on an xpath.
  */
enum CopyUsing:
  /** `ignoreCase`/`multiline` are written as `options` only when one is set: an absent `options`
    * and one with both flags `false` mean the same to the engine, which omits it too.
    */
  case Regex(pattern: String, ignoreCase: Boolean = false, multiline: Boolean = false)
  case JsonPath(path: String)

  /** `namespaces` is Mountebank's `ns` map (prefix to URI) for the prefixes `path` uses, written
    * only when non-empty. Engine >= 0.22.0 (rift#1326); an older one drops it.
    */
  case XPath(path: String, namespaces: Map[String, String] = Map.empty)

  private[dsl] def toJson: Json = this match
    case CopyUsing.Regex(pattern, ignoreCase, multiline) =>
      val options =
        if ignoreCase || multiline then
          Vector(
            "options" -> Json.obj(
              "ignoreCase" -> Json.Bool(ignoreCase),
              "multiline" -> Json.Bool(multiline)
            )
          )
        else Vector.empty
      Json.Obj(Vector("method" -> Json.Str("regex"), "selector" -> Json.Str(pattern)) ++ options)
    case CopyUsing.JsonPath(path) =>
      Json.obj("method" -> Json.Str("jsonpath"), "selector" -> Json.Str(path))
    case CopyUsing.XPath(path, namespaces) =>
      val ns =
        if namespaces.nonEmpty then
          Vector("ns" -> Json.Obj(namespaces.toVector.map((k, v) => k -> Json.Str(v))))
        else Vector.empty
      Json.Obj(Vector("method" -> Json.Str("xpath"), "selector" -> Json.Str(path)) ++ ns)

def regex(pattern: String, ignoreCase: Boolean = false, multiline: Boolean = false): CopyUsing =
  CopyUsing.Regex(pattern, ignoreCase, multiline)
def jsonPathUsing(path: String): CopyUsing = CopyUsing.JsonPath(path)
def xpathUsing(path: String, namespaces: Map[String, String] = Map.empty): CopyUsing =
  CopyUsing.XPath(path, namespaces)

/** The key a `.lookup(...)` behavior reads from the request — `copyFrom(query("user"))`. */
final case class LookupKey private[dsl] (fieldJson: Json)

def copyFrom(selector: FieldSelector): LookupKey = LookupKey(selector.locatorJson)
