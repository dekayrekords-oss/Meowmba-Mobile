#!/usr/bin/env bash
# Prepare the Java compiler assets used by the Meow Chat QA build.
set -euo pipefail

android="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
destination="${1:-$android/../validation/native-compiler-probe}"
mkdir -p "$destination"
destination="$(cd "$destination" && pwd)"
scratch="$(mktemp -d "$destination/.prepare.XXXXXX")"
trap 'rm -r -- "$scratch"' EXIT

ecj=ecj-4.12.jar
api=aosp-android-36.jar
ecj_hash=69dad18a1fcacd342a7d44c5abf74f50e7529975553a24c64bce0b29b86af497
api_hash=738e68485655e955b2703adfdd838f27b62a2f5fc4f95b2ad1be82ca3d7a9f46

matches_digest() {
    [ -f "$2" ] && printf '%s  %s\n' "$1" "$2" | shasum -a 256 -c -s -
}

if ! matches_digest "$ecj_hash" "$destination/$ecj"; then
    curl --fail --silent --show-error --location --retry 2 \
        'https://archive.eclipse.org/eclipse/downloads/drops4/R-4.12-201906051800/ecj-4.12.jar' -o "$scratch/$ecj"
    matches_digest "$ecj_hash" "$scratch/$ecj"
    mv "$scratch/$ecj" "$destination/$ecj"
fi
if ! matches_digest "$api_hash" "$destination/$api"; then
    curl --fail --silent --show-error --location --retry 2 \
        'https://android.googlesource.com/platform/prebuilts/sdk/+/android-16.0.0_r2/36/public/android.jar?format=TEXT' \
        | base64 --decode > "$scratch/$api"
    matches_digest "$api_hash" "$scratch/$api"
    mv "$scratch/$api" "$destination/$api"
fi

# ECJ uses this compile-time linkage class for Java 8 lambdas. D8 desugars the generated app.
mkdir "$scratch/linkage"
"${JAVA_HOME:+$JAVA_HOME/bin/}javac" --release 8 -d "$scratch/linkage" \
    "$android/coding-runtime/compiler-stubs/java/lang/invoke/LambdaMetafactory.java"
cp "$destination/$api" "$scratch/meow-compile-api-36.jar"
"${JAVA_HOME:+$JAVA_HOME/bin/}jar" --update --file "$scratch/meow-compile-api-36.jar" -C "$scratch/linkage" java
mv "$scratch/meow-compile-api-36.jar" "$destination/meow-compile-api-36.jar"
printf 'Offline Java compiler inputs prepared at %s\n' "$destination"
