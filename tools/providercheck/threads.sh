#!/bin/bash
# bash threads.sh NAME FROM COUNT [-Dprov.slowchange=12 -Dprov.moremoves=1 -Dprov.ms=3000]: rounds of ThreadsTest; the log of a wrong one is in build/threads-SEED.log
cd "$(dirname "$0")" || exit 1
name=$1 from=$2 count=$3; shift 3
gradle -q testClasses -Dprov.fast=1 2>&1 | grep "^e:" && exit 1
cp=$(gradle -q printClasspath -Dprov.fast=1 2>/dev/null | tail -1)
java --add-opens java.base/java.io=ALL-UNNAMED -Dprov.from=$from -Dprov.count=$count "$@" -cp "$cp" org.junit.runner.JUnitCore com.tjshea.vault.ThreadsTest > build/$name.log 2>&1
echo "== $name: $(grep 'rounds went wrong' build/$name.log)"; grep "^seed" build/$name.log | cut -c1-260
