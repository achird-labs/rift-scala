#!/usr/bin/env bash
#
# Replace the vendored sdk-conformance corpus with the engine release's own copy (#215).
#
#   scripts/refresh-corpus.sh <engine-version>     e.g. 0.26.0 (no leading v)
#
# Run by scripts/bump.sh on every rift-java bump, so the bump PR carries the corpus of the engine it
# pins; run by hand to repair a drifted snapshot. This is the procedure in
# conformance/src/test/resources/corpus/PROVENANCE.md, unchanged: download the release asset, verify
# its published sha256 before touching anything, then mirror it wholesale (fixtures the release
# removed disappear too). Nothing in the build downloads the corpus; this runs once per bump and its
# output is committed. CorpusVersionSpec fails if the two ever drift again.
#
# Two copies are refreshed from the one archive:
#   - conformance/src/test/resources/corpus/   corpus/ + README.md + manifest.json (G1-G3 replay),
#                                               plus schema/imposter.schema.json
#   - model/src/test/resources/corpus/          corpus/imposters/*.json only (CorpusRoundTripSpec)
#
# Paths are relative to the current directory, which must be the repo root, as for scripts/bump.sh:
# bump-selftest.sh runs bump.sh from a sandbox, and a script that found the repo through its own
# location would write the real tree from there.
#
# RIFT_CORPUS_ARCHIVE=<path> uses a local archive and its <path>.sha256 instead of downloading.

set -euo pipefail

VERSION="${1:?usage: refresh-corpus.sh <engine-version>}"
VERSION="${VERSION#v}"
CONFORMANCE="${PWD}/conformance/src/test/resources/corpus"
MODEL="${PWD}/model/src/test/resources/corpus"
for dir in "${CONFORMANCE}" "${MODEL}"; do
  if [ ! -f "${dir}/PROVENANCE.md" ]; then
    echo "No ${dir#"${PWD}/"}/PROVENANCE.md here; run this from the rift-scala repo root." >&2
    exit 1
  fi
done
ASSET="sdk-conformance-v${VERSION}.tar.gz"
URL="https://github.com/achird-labs/rift/releases/download/v${VERSION}/${ASSET}"

WORK="$(mktemp -d)"
trap 'rm -rf "${WORK}"' EXIT

if [ -n "${RIFT_CORPUS_ARCHIVE:-}" ]; then
  cp "${RIFT_CORPUS_ARCHIVE}" "${WORK}/${ASSET}"
  cp "${RIFT_CORPUS_ARCHIVE}.sha256" "${WORK}/${ASSET}.sha256"
else
  if ! curl -fsSL --retry 3 --retry-all-errors -o "${WORK}/${ASSET}" "${URL}" \
     || ! curl -fsSL --retry 3 --retry-all-errors -o "${WORK}/${ASSET}.sha256" "${URL}.sha256"; then
    echo "Could not download ${URL} (or its .sha256)." >&2
    echo "Does engine v${VERSION} publish an sdk-conformance asset?" >&2
    exit 1
  fi
fi

# The .sha256 names the file as the release built it; check the hash alone so a path prefix in it
# cannot make the check pass against a different file, or fail against the right one.
EXPECTED="$(awk '{print $1; exit}' "${WORK}/${ASSET}.sha256")"
if command -v sha256sum >/dev/null 2>&1; then
  ACTUAL="$(sha256sum "${WORK}/${ASSET}" | awk '{print $1}')"
else
  ACTUAL="$(shasum -a 256 "${WORK}/${ASSET}" | awk '{print $1}')"
fi
if [ -z "${EXPECTED}" ] || [ "${EXPECTED}" != "${ACTUAL}" ]; then
  echo "Checksum mismatch for ${ASSET}: expected '${EXPECTED}', got '${ACTUAL}'. Nothing was changed." >&2
  exit 1
fi

tar -xzf "${WORK}/${ASSET}" -C "${WORK}"
# The archive's top directory has carried the version both with and without its `v`.
SRC="${WORK}/sdk-conformance-v${VERSION}"
[ -d "${SRC}" ] || SRC="${WORK}/sdk-conformance-${VERSION}"
# schema/ ships from engine 0.22.0 (#217); the pin is past that, so its absence is a broken archive.
for required in "${SRC}/corpus/imposters" "${SRC}/README.md" "${SRC}/manifest.json" \
  "${SRC}/schema/imposter.schema.json"; do
  if [ ! -e "${required}" ]; then
    echo "${ASSET} has no ${required#"${WORK}/"}; refusing a partial refresh." >&2
    exit 1
  fi
done
if ! grep -q "\"engineVersion\": *\"v${VERSION}\"" "${SRC}/manifest.json"; then
  echo "${ASSET}'s manifest.json does not name engine v${VERSION}; refusing." >&2
  exit 1
fi

# PROVENANCE.md is this repo's own file, not the release's: keep it across the mirror.
cp "${CONFORMANCE}/PROVENANCE.md" "${WORK}/conformance-PROVENANCE.md"
cp "${MODEL}/PROVENANCE.md" "${WORK}/model-PROVENANCE.md"

rsync -a --delete "${SRC}/corpus/" "${CONFORMANCE}/"
cp "${SRC}/README.md" "${CONFORMANCE}/README.md"
cp "${SRC}/manifest.json" "${CONFORMANCE}/manifest.json"
cp "${WORK}/conformance-PROVENANCE.md" "${CONFORMANCE}/PROVENANCE.md"
# The engine's imposter JSON Schema (#217), kept under corpus/schema/ so the mirror above owns it.
mkdir -p "${CONFORMANCE}/schema"
cp "${SRC}/schema/imposter.schema.json" "${CONFORMANCE}/schema/imposter.schema.json"

rsync -a --delete --include='*.json' --exclude='*' "${SRC}/corpus/imposters/" "${MODEL}/"
cp "${WORK}/model-PROVENANCE.md" "${MODEL}/PROVENANCE.md"

echo "Refreshed the vendored corpus to sdk-conformance v${VERSION}."
