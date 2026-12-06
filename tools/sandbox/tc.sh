#!/bin/bash
# tc.sh <srcroot> <out> [extra kotlinc args] : build stubs jar, type-check all main code
cd ${STUBS:-/home/claude/stubs} && rm -rf cls && mkdir cls && javac -nowarn -d cls $(find src -name "*.java") 2>&1 | grep -A2 "error" | head -20; (cd cls && jar cf ../android-stubs.jar .)
SRC=$1; OUT=$2; shift 2
EXTRACP=${STUBS:-/home/claude/stubs}/android-stubs.jar /home/claude/tools/kc.sh $OUT "$@" $SRC/app/src/main/java/tw/mj/bot/*.kt 2>&1 | grep -v "^Picked" | grep -E "error|warning: .*deprecated" | grep error | sed 's/^.*bot\///'
echo "typecheck done"
