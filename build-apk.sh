#!/usr/bin/env bash
set -euo pipefail

echo "=== DLS Autopilot Java 17 APK Build Check ==="
if ! command -v java >/dev/null 2>&1; then
  echo "Error: Java 17 JDK পাওয়া যায়নি। অনুগ্রহ করে Temurin JDK 17 ইনস্টল করুন।"
  exit 1
fi

JAVA_VER=$(java -version 2>&1 | head -n 1)
echo "Detected Java: $JAVA_VER"

if [ -x "./gradlew" ]; then
  ./gradlew assembleDebug --no-daemon
elif command -v gradle >/dev/null 2>&1; then
  gradle assembleDebug --no-daemon
else
  echo "Error: ./gradlew বা gradle পাওয়া যায়নি। Android Studio দিয়ে খুলুন অথবা Gradle 8.9 ইনস্টল করুন।"
  exit 1
fi

echo "APK তৈরি হয়েছে: app/build/outputs/apk/debug/app-debug.apk"
