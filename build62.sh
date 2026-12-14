#!/bin/bash
cd /home/user/tfa
export JAVA_HOME=/home/user/throne-build/jdk-17.0.13+11
export PATH="$JAVA_HOME/bin:/home/user/throne-build/gradle-8.14.8/bin:$PATH"
export ANDROID_HOME=/home/user/throne-build/android-sdk
export ANDROID_NDK_HOME=/home/user/throne-build/android-ndk-r28c
export GOPATH=/home/user/gopath
export GOMODCACHE=/home/user/gopath/pkg/mod
export PATH="/home/user/throne-build/go/bin:$PATH"
exec ./gradlew :app:assembleOssDebug --no-daemon -Dorg.gradle.jvmargs="-Xmx2048m" -Dorg.gradle.workers=1 -Dkotlin.compiler.execution.strategy=in-process -Dkotlin.daemon.jvmargs="-Xmx512m"
