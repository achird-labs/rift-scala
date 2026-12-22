# Corpus fixtures — provenance

These 15 imposter fixtures are vendored verbatim from the Rift engine's published SDK conformance
corpus: **`sdk-conformance-v0.26.0.tar.gz`** (GitHub release asset for engine `v0.26.0`), under
`corpus/imposters/`. The corpus is the engine-canonical single source of truth for DSL↔engine
parity (RFC-003 §9.2); `CorpusRoundTripSpec` round-trips each through the model.

Version-locked to the engine pinned by this build (`RiftVersions.engine`, via `rift-java`).
`scripts/refresh-corpus.sh`, which `scripts/bump.sh` runs on every rift-java bump, refreshes these
from the matching `sdk-conformance-v<version>` release together with the conformance module's copy
(`conformance/src/test/resources/corpus/`, procedure in its `PROVENANCE.md`). `CorpusVersionSpec`
fails if the two copies differ or the corpus names another engine.
