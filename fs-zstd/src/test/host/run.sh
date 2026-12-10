#!/bin/sh
set -eu
root=$(CDPATH='' cd -- "$(dirname -- "$0")/../../../.." && pwd)
test_dir="$root/fs-zstd/src/test/host"
native="$root/fs-zstd/src/main/cpp"
build=$(mktemp -d "${TMPDIR:-/tmp}/twig-zstd-test.XXXXXX")
trap 'rm -rf "$build"' EXIT HUP INT TERM
cc -shared -fPIC -DZSTD_DISABLE_ASM -DZSTD_MULTITHREAD=0 -DXXH_NAMESPACE=TWIGZSTD_ \
    -I"$native/zstd" -I"$native/zstd/common" -I"$native/zstd/decompress" \
    "$native"/zstd/common/*.c "$native"/zstd/decompress/*.c -o "$build/libtwigzstddecode.so"
# shellcheck disable=SC2016  # $ORIGIN must stay literal for the linker
c++ -std=c++17 -shared -fPIC -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" \
    -I"$native/zstd" "$native/zstd_jni.cpp" "$test_dir/zstd_test_jni.cpp" \
    -L"$build" -Wl,-rpath,'$ORIGIN' -ltwigzstddecode -lzstd -o "$build/libtwigzstdtest.so"
ln -s libtwigzstdtest.so "$build/libtwigzstd.so"
# Use a standalone compiler, or set KOTLIN_COMPILER_CP and KOTLIN_STDLIB to cached jars.
if [ -n "${KOTLIN_COMPILER_CP:-}" ]; then
    "$JAVA_HOME/bin/java" -cp "$KOTLIN_COMPILER_CP" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler \
        -no-stdlib -no-reflect -classpath "$KOTLIN_STDLIB" -d "$build" \
        "$root/fs-zstd/src/main/kotlin/com/twig/fs/zstd/ZstdInputStream.kt"
else
    kotlinc "$root/fs-zstd/src/main/kotlin/com/twig/fs/zstd/ZstdInputStream.kt" -d "$build"
    KOTLIN_STDLIB=$(dirname "$(command -v kotlinc)")/../lib/kotlin-stdlib.jar
fi
"$JAVA_HOME/bin/javac" -cp "$build:$KOTLIN_STDLIB" -d "$build" "$test_dir/NativeZstdHostTest.java"
"$JAVA_HOME/bin/java" -Xcheck:jni -Xmx512m -Djava.library.path="$build" -cp "$build:$KOTLIN_STDLIB" \
    com.twig.fs.zstd.NativeZstdHostTest
