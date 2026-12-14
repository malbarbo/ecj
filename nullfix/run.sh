#!/usr/bin/env bash
# Fixed-point @Nullable inference over the batch compiler of this repository.
# Usage: run.sh <label> <max-rounds> <package>... | all
#        run.sh --map
#   package: relative to org/eclipse/jdt/internal/compiler (e.g. lookup), or "all".
#   --map: runs "all" in both modes to the fixed point and replaces the tracked map/.
# Env: ECJ_SRC (the source to analyse; default: the batch project beside this directory),
#   ECJ_CLASSES (the ecj that runs the analysis; default: ECJ_SRC, compiled into build/ecj),
#   NNBD_LOCATIONS (THIS tool's option: the DefaultLocation list the injected @NonNullByDefault
#   carries; unset = the annotation's own default, which leaves array components unannotated),
#   NULLFIX_LEVELS (THIS tool's option: facts / edges / writes per position, `x` / `x[]` / `x<0>`;
#   read the result with `cascade.py results/<label> --levels`).
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"

if [ "${1:-}" = --map ]; then
  [ $# -eq 1 ] || { echo "run.sh: --map takes no other argument" >&2; exit 2; }
  "$HERE/run.sh" map 60 all
  # The arrays mode: every location of the default, and the components of the arrays.
  NNBD_LOCATIONS="PARAMETER, RETURN_TYPE, FIELD, TYPE_BOUND, TYPE_ARGUMENT, ARRAY_CONTENTS" \
    "$HERE/run.sh" map-arrays 60 all
  for mode in map map-arrays; do
    rm -rf "${HERE:?}/$mode.new"; mkdir "$HERE/$mode.new"
    cp "$HERE/results/$mode/"{nullable,unresolved,ignored}.tsv "$HERE/$mode.new/"
    # The last column is the seconds of the round, which change from run to run.
    sed 's/\t[^\t]*$//' "$HERE/results/$mode/rounds.tsv" > "$HERE/$mode.new/rounds.tsv"
  done
  rm -rf "${HERE:?}/map"; mkdir "$HERE/map"
  mv "$HERE/map.new" "$HERE/map/default"; mv "$HERE/map-arrays.new" "$HERE/map/arrays"
  exit 0
fi
[ $# -ge 3 ] || { sed -n '2,5p' "$0" >&2; exit 2; }

LABEL="$1"; ROUNDS="$2"; shift 2
BATCH="$HERE/../org.eclipse.jdt.core.compiler.batch/src"
ECJ_SRC="${ECJ_SRC:-$BATCH}"
WORK="$HERE/work/$LABEL"
OUT="$HERE/results/$LABEL"
rm -rf "$WORK" "$OUT"; mkdir -p "$WORK" "$HERE/build"
if [ -z "${ECJ_CLASSES:-}" ]; then
  ECJ_CLASSES="$HERE/build/ecj"
  rm -rf "$ECJ_CLASSES"; mkdir -p "$ECJ_CLASSES"
  # JDTCompilerAdapter needs Ant. The resources are the parser's tables and the messages.
  (cd "$ECJ_SRC" && find . -name '*.java' ! -name JDTCompilerAdapter.java) > "$HERE/build/sources.txt"
  (cd "$ECJ_SRC" && javac -nowarn -proc:none -d "$ECJ_CLASSES" "@$HERE/build/sources.txt" 2> "$HERE/build/javac.log") ||
    { cat "$HERE/build/javac.log" >&2; exit 1; }
  (cd "$ECJ_SRC" && find . \( -name '*.rsc' -o -name '*.props' -o -name '*.properties' \) -exec cp --parents -t "$ECJ_CLASSES" {} +)
fi
cp -r "$ECJ_SRC" "$WORK/src"
rm -f "$WORK/src/org/eclipse/jdt/core/JDTCompilerAdapter.java"
cp -r "$HERE/annotations/org/eclipse/jdt/annotation" "$WORK/src/org/eclipse/jdt/"
cp -r "$WORK/src" "$WORK/orig"
BASE="$WORK/src/org/eclipse/jdt/internal/compiler"
if [ "${1:-}" = all ]; then
  set -- $(cd "$BASE" && find . -name '*.java' -printf '%h\n' | sort -u | sed 's|^\./||')
fi
for p in "$@"; do
  if [ "$p" = . ]; then pkg=org.eclipse.jdt.internal.compiler; else pkg="org.eclipse.jdt.internal.compiler.${p//\//.}"; fi
  if [ -n "${NNBD_LOCATIONS:-}" ]; then
    locs=$(echo "$NNBD_LOCATIONS" | sed -E 's/([A-Z_]+)/org.eclipse.jdt.annotation.DefaultLocation.\1/g')
    printf '@org.eclipse.jdt.annotation.NonNullByDefault({%s})\npackage %s;\n' "$locs" "$pkg" > "$BASE/$p/package-info.java"
  else
    printf '@org.eclipse.jdt.annotation.NonNullByDefault\npackage %s;\n' "$pkg" > "$BASE/$p/package-info.java"
  fi
done
javac -nowarn -d "$HERE/build" -cp "$ECJ_CLASSES" "$HERE/src/nullfix/NullFix.java"
java -Xmx6g -cp "$HERE/build:$ECJ_CLASSES" nullfix.NullFix "$WORK/src" "$OUT" "$ROUNDS" \
  -17 -proceedOnError -nowarn -maxProblems 2147483647 -annotationpath "$HERE/eea" \
  "-warn:+nullAnnot(org.eclipse.jdt.annotation.Nullable|org.eclipse.jdt.annotation.NonNull|org.eclipse.jdt.annotation.NonNullByDefault),+null,+nullDereference,+nullAnnotConflict,+syntacticAnalysis"
(cd "$WORK" && diff -ru orig src > "$OUT/annotated.patch" || true)
echo "patch: $(grep -c '^+[^+]' "$OUT/annotated.patch") changed lines"
