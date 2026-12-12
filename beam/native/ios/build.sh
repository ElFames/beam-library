#!/usr/bin/env bash
# Compila el shim Swift de CryptoKit (BeamCryptoKit.swift, cifrado del transporte) como librería
# estática + cabecera Objective-C generada, para cada target Apple que consume `src/iosMain` vía
# cinterop. Lo lanza Gradle solo (tarea `buildBeamCryptoKit`) cuando cambia el .swift; también se
# puede ejecutar a mano. A iOS 17 (sin shims de back-deployment de Swift).
set -euo pipefail
cd "$(dirname "$0")"

build_kit() {
    local kit="$1" name="$2" triple="$3" sdk_name="$4"
    local out="build/$name"
    mkdir -p "$out"
    local sdk_path
    sdk_path=$(xcrun --sdk "$sdk_name" --show-sdk-path)
    echo "== $kit: $name ($triple) =="
    xcrun swiftc -emit-library -emit-module -static \
        -module-name "$kit" \
        -emit-objc-header-path "$out/$kit-Swift.h" \
        -emit-module-path "$out/$kit.swiftmodule" \
        -target "$triple" \
        -sdk "$sdk_path" \
        "$kit.swift" \
        -o "$out/lib$kit.a"
}

build_kit BeamCryptoKit "iosArm64" "arm64-apple-ios17.0" "iphoneos"
build_kit BeamCryptoKit "iosSimulatorArm64" "arm64-apple-ios17.0-simulator" "iphonesimulator"
build_kit BeamCryptoKit "iosX64" "x86_64-apple-ios17.0-simulator" "iphonesimulator"

echo "OK: beam/native/ios/build/<target>/"
