#!/bin/bash
# Random orders of everything that can happen to files other apps change: bash random.sh COUNT [FROM [-D options for one kind only]]
cd "$(dirname "$0")" || exit 1
count=${1:-400} from=${2:-1}; shift; shift
gradle -q testClasses 2>&1 | grep "^e:" && exit 1
cp=$(gradle -q printClasspath 2>/dev/null | tail -1)
one() { java --add-opens java.base/java.io=ALL-UNNAMED -Dedit.from=$from -Dedit.count=$count "${@:2}" -cp "$cp" org.junit.runner.JUnitCore com.tjshea.vault.RandomEditsTest > "build/random-$1.log" 2>&1; echo "$1: $(grep "orders went wrong" "build/random-$1.log" || tail -3 "build/random-$1.log")"; }
if [ $# -gt 0 ]; then one one "$@"; cat build/random-one.log; exit; fi
one plain & one kills -Dedit.kills=1 & one full -Dedit.full=1 & wait
