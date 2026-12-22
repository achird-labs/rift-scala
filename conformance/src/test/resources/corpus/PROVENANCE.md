# Provenance and refresh procedure

This directory is a **vendored, version-locked snapshot** of the engine's `sdk-conformance`
corpus (see `README.md` in this same directory for the corpus's own normative contract). It is
copied in wholesale, not generated — there is no build-time download step, so `sbt compile` /
`sbt test` never touch the network.

## Version lock

The corpus version **is** the engine version — there is no independent corpus versioning
(`README.md`'s `manifest.json` section). This SDK pins the engine transitively through
`Dependencies.riftJava` in `project/Dependencies.scala`, and `RiftVersions.engine`
(`bridge/src/main/scala/rift/bridge/RiftVersions.scala`) reports the engine that pin resolves to.
`manifest.json`'s `engineVersion` must always be that engine, and `CorpusVersionSpec` fails the
build when it is not. It also fails when the model module's round-trip copy
(`model/src/test/resources/corpus/`) differs from `imposters/` here.

**Never hand-edit `manifest.json`'s `engineVersion`**; refresh the corpus instead.

## Refresh procedure

`scripts/refresh-corpus.sh <engine-version>`, run from the repo root, does the whole refresh:

1. downloads `sdk-conformance-v<version>.tar.gz` and its `.sha256` from the engine's GitHub
   release (`achird-labs/rift`, tag `v<version>`), or takes a local archive from
   `RIFT_CORPUS_ARCHIVE=<path>` (with `<path>.sha256` beside it);
2. verifies the checksum before touching anything, and refuses an archive whose `manifest.json`
   names another engine;
3. mirrors the archive's `corpus/` over this directory with deletions, copies its `README.md` and
   `manifest.json`, and mirrors `corpus/imposters/*.json` over the model module's copy. Fixtures
   the release removed disappear. Both `PROVENANCE.md` files are kept. The archive's
   `schema/imposter.schema.json` (engine 0.22.0+) is copied to `schema/` here, where
   `CorpusSchemaSpec` validates every document the DSL and the codec write against it (#217).

`scripts/bump.sh` runs it on every rift-java bump, including the daily automated one, so the bump
PR carries the corpus of the engine it pins and is reviewed and tested with it. After a refresh,
re-run the conformance gate and update `CorpusG2Spec`'s buckets for any fixture that is new or
changed shape: the `"every corpus fixture is accounted for"` test fails loudly on an untriaged
fixture id, and a changed fixture fails its own G2 comparison.

## Why not an sbt `fetchCorpus` task

The download is a shell script, `scripts/refresh-corpus.sh`, rather than sbt `Def.task` plumbing
(streaming a `.tar.gz` through `IO`, a real HTTP client without a new dependency, a checksum
failure as a build error rather than a stack trace). It runs once per engine bump, inside the bump
itself, and its output is committed: the build and CI test runs never touch the network.
