#!/bin/bash
# kc.sh <out> <files...>  : kotlinc via embeddable compiler
G=/opt/gradle-8.14.3/lib
CP=$G/kotlin-compiler-embeddable-2.0.21.jar:$G/kotlin-stdlib-2.0.21.jar:$G/kotlin-script-runtime-2.0.21.jar:$G/kotlin-reflect-2.0.21.jar:$G/trove4j-1.0.20200330.jar:$G/kotlinx-coroutines-core-jvm-1.6.4.jar:$G/kotlin-daemon-embeddable-2.0.21.jar:$G/annotations-24.0.1.jar
OUT=$1; shift
mkdir -p $OUT
java -Xmx3g -cp $CP org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -cp $G/kotlin-stdlib-2.0.21.jar:$G/junit-4.13.2.jar:$G/hamcrest-core-1.3.jar${EXTRACP:+:$EXTRACP} -d $OUT -nowarn "$@" 2>&1 | grep -v "^warning" | head -40
