package rift.conformance

import java.nio.file.{Files, Path}

import scala.io.Source
import scala.util.Using

import zio.test.*

import rift.bridge.RiftVersions

/** The vendored corpus is the pinned engine's own (#215). PROVENANCE.md's version lock had nothing
  * enforcing it, and the daily rift-java bump moved the engine from 0.14.0 to 0.26.0 while
  * `manifest.json` stayed at `v0.14.0` and the fixtures fell behind. `scripts/bump.sh` now
  * refreshes the corpus in the bump itself; this is the backstop when that step is skipped.
  */
object CorpusVersionSpec extends ZIOSpecDefault:

  private def resource(path: String): String =
    Using.resource(Source.fromResource(path))(_.mkString)

  def spec = suite("vendored corpus version lock (#215)")(
    test("manifest.json's engineVersion is the engine rift-java pins") {
      assertTrue(Corpus.manifest.engineVersion == s"v${RiftVersions.engine}")
    },
    test("the model module's copy holds exactly these fixtures, byte for byte") {
      // Forked with `user.dir` at the repo root (see the conformance settings, as for ParitySpec):
      // the model module's test resources are not on this module's classpath.
      val modelDir = Path.of(sys.props("user.dir"), "model/src/test/resources/corpus")
      val ids = Corpus.fixtures.map(_.id)
      val modelIds = Using
        .resource(Files.list(modelDir))(
          _.toArray.toVector.map(_.asInstanceOf[Path].getFileName.toString)
        )
        .collect { case n if n.endsWith(".json") => n.stripSuffix(".json") }
      val differing = ids.filter { id =>
        val copy = modelDir.resolve(s"$id.json")
        !Files.exists(copy) || Files.readString(copy) != resource(s"corpus/imposters/$id.json")
      }
      assertTrue(modelIds.sorted == ids.sorted, differing.isEmpty)
    }
  )
