#!/usr/bin/env bash
# Builds calcite-provider (or the Calcite server) from a pinned Calcite checkout.
#
#   ./build.sh                        # debug provider build
#   ./build.sh --release              # release provider build
#   ./build.sh --release --server     # release Calcite server build (for benchmarks)
#
# Calcite is MIT-licensed. This script clones it into .calcite/ (kept out of git)
# at the commit in CALCITE_VERSION, copies src/calcite_provider.calx into its src/ tree, and
# builds that program. It never modifies the tracked SteelWorldGen tree.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
REV="$(tr -d '[:space:]' < "$ROOT/CALCITE_VERSION")"
CHECKOUT="${CALCITE_CHECKOUT:-$ROOT/.calcite}"
MODE="debug"
SERVER=false
CALX="${CALX:-}"

for arg in "$@"; do
  case "$arg" in
    --release) MODE="release" ;;
    --debug) MODE="debug" ;;
    --server) SERVER=true ;;
    -h|--help)
      sed -n '2,10p' "$0"
      exit 0
      ;;
    *)
      echo "calcite-provider: unknown argument: $arg" >&2
      exit 2
      ;;
  esac
done

if [ -z "$CALX" ]; then
  if command -v calx >/dev/null 2>&1; then
    CALX="$(command -v calx)"
  else
    echo "calcite-provider: calx was not found." >&2
    echo "Run 'mise install' in the project root to install the pinned Calx tool," >&2
    echo "or set CALX to a calx executable." >&2
    exit 1
  fi
fi

if [ ! -d "$CHECKOUT/.git" ]; then
  echo "calcite-provider: cloning Calcite into $CHECKOUT" >&2
  mkdir -p "$(dirname "$CHECKOUT")"
  git clone https://github.com/ellipog/calcite "$CHECKOUT"
fi

if [ "$(git -C "$CHECKOUT" rev-parse HEAD 2>/dev/null || true)" != "$REV" ]; then
  echo "calcite-provider: checking out Calcite $REV" >&2
  git -C "$CHECKOUT" fetch origin "$REV" || git -C "$CHECKOUT" fetch origin
  git -C "$CHECKOUT" checkout --detach "$REV"
fi

OUT="$ROOT/target/$MODE"
mkdir -p "$OUT"
ARGS=(build --cpu x86-64-v3)
if [ "$MODE" = "release" ]; then
  ARGS+=(--release)
fi
if [ "$SERVER" = true ]; then
  echo "calcite-provider: building Calcite server ($MODE) with $CALX" >&2
  ( cd "$CHECKOUT" && "$CALX" "${ARGS[@]}" src/calcite.calx -o "$OUT/calcite" )
  echo "calcite-provider: built $OUT/calcite" >&2
else
  COPIED="$CHECKOUT/src/calcite_provider.calx"
  trap 'rm -f "$COPIED"' EXIT
  cp "$ROOT/src/calcite_provider.calx" "$COPIED"
  echo "calcite-provider: building ($MODE) with $CALX" >&2
  ( cd "$CHECKOUT" && "$CALX" "${ARGS[@]}" src/calcite_provider.calx -o "$OUT/calcite-provider" )
  echo "calcite-provider: built $OUT/calcite-provider" >&2
fi