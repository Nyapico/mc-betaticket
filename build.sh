#!/usr/bin/env bash
# DomBetaTicket のビルド（Gradle 不使用。paper-api に対して直接コンパイルする）
#
# 使い方:
#   bash build.sh
#
# 出力:
#   dist/DomBetaTicket-<version>.jar   （version は src/main/resources/plugin.yml から読む）
#
# 必要なもの:
#   - JDK 21 以上（javac / jar）
#   - paper-api / adventure の jar、MySqlPlayerBridge の jar（参照のみ）
#
# 依存 jar は次の順で探す:
#   1. 環境変数 LIBS に jar を置いたディレクトリを指定
#   2. このリポジトリ直下の libs/
#   3. ../NationSystem/libs/（同じ作業ツリーに置いてある前提）
#   4. ~/.gradle/caches 以下（guava）
set -e

ROOT="$(cd "$(dirname "$0")" && pwd)"
MODULE="$ROOT/dombetaticket"
SRC="$MODULE/src/main/java"
RES="$MODULE/src/main/resources"
OUT="$ROOT/build"
DIST="$ROOT/dist"

# CRLF の plugin.yml でも tr で CR を除去し、
# バージョン文字列に \r が混ざってファイル名が壊れる（ls では見えるのに開けない jar ができる）。
VERSION="$(grep -E '^version:' "$RES/plugin.yml" | head -1 | tr -d '\r' | awk '{print $2}')"
[ -n "$VERSION" ] || { echo "plugin.yml から version を読めませんでした" >&2; exit 1; }

# --- 依存 jar を集める -------------------------------------------------------
CP=""
add_dir() {
  [ -d "$1" ] || return 0
  for j in "$1"/*.jar; do
    [ -e "$j" ] || continue
    CP="$CP:$j"
  done
}

add_dir "${LIBS:-}"
add_dir "$ROOT/libs"
add_dir "$ROOT/../NationSystem/libs"

# 環境ごとのライブラリ置き場は build.local.sh に EXTRA_LIBS=... と書ける（リポジトリには含めない）
[ -f "$ROOT/build.local.sh" ] && . "$ROOT/build.local.sh"
add_dir "${EXTRA_LIBS:-}"

# MySqlPlayerBridge（参加同期ロックの判定）。softdepend なので参照するだけで、成果物には含めない。
# MPB_JAR で明示するか、libs/ に置く。無ければ本番と同じ r4 の成果物、それも無ければ成果物の最新を拾う
# （isJoinSyncLocked / inventoryReceipts を持つ版が要る）
MPB_R4="$ROOT/libs/MySqlPlayerBridge.jar"
case "$CP" in
  *MySqlPlayerBridge*) ;;
  *)
    if [ -z "${MPB_JAR:-}" ] && [ -f "$MPB_R4" ]; then
      MPB_JAR="$MPB_R4"
    fi
    if [ -z "${MPB_JAR:-}" ]; then
      MPB_JAR="$(find "$ROOT/libs" -name 'MySqlPlayerBridge-*.jar' -printf '%T@ %p\n' 2>/dev/null | sort -n | tail -1 | cut -d' ' -f2-)"
    fi
    [ -n "$MPB_JAR" ] && CP="$CP:$MPB_JAR"
    ;;
esac

# paper-api の Material 等は guava の型に依存する。無いと
# 「Cannot attach type annotations ... Multimap not found」でコンパイルが落ちる
case "$CP" in
  *guava*) ;;
  *)
    GUAVA="$(find "$HOME/.gradle/caches" /opt/minecraft/libraries -iname 'guava-*-jre.jar' 2>/dev/null | sort -V | tail -1)"
    [ -n "$GUAVA" ] && CP="$CP:$GUAVA"
    ;;
esac

CP="${CP#:}"
[ -n "$CP" ] || { echo "依存 jar が見つかりません。LIBS を指定してください" >&2; exit 1; }

case "$CP" in
  *MySqlPlayerBridge*) ;;
  *) echo "MySqlPlayerBridge の jar が見つかりません。MPB_JAR で指定してください" >&2; exit 1 ;;
esac

case "$CP" in
  *paper-api*) ;;
  *) echo "paper-api が見つかりません。libs/ に置くか LIBS を指定してください" >&2; exit 1 ;;
esac

# --- コンパイル --------------------------------------------------------------
rm -rf "$OUT"
mkdir -p "$OUT/classes" "$DIST"

echo "== version: $VERSION"
echo "== compile: $SRC"
find "$SRC" -name '*.java' > "$OUT/sources.txt"
javac -nowarn -encoding UTF-8 --release 21 -cp "$CP" -d "$OUT/classes" @"$OUT/sources.txt"

# --- パッケージング ----------------------------------------------------------
cp -r "$RES/." "$OUT/classes/"
JAR="$DIST/DomBetaTicket-$VERSION.jar"
rm -f "$JAR"
(cd "$OUT/classes" && jar --create --file "$JAR" .)

echo "== built: $JAR"
echo "OK"
