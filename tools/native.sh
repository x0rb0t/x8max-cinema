#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
root=$PWD
sdk=${ANDROID_HOME:-"$HOME/Library/Android/sdk"}
export ANDROID_NDK_ROOT=${ANDROID_NDK_ROOT:-"$sdk/ndk/27.0.12077973"}
bins=("$ANDROID_NDK_ROOT"/toolchains/llvm/prebuilt/*/bin)
bin=${bins[0]}
export PATH="$bin:$sdk/cmake/3.22.1/bin:$PATH"
abi=${1:-armeabi-v7a}
case "$abi" in
  armeabi-v7a) triple=armv7a-linux-androideabi; host=arm-linux-androideabi; ot=android-arm;;
  arm64-v8a) triple=aarch64-linux-android; host=$triple; ot=android-arm64;;
  *) exit 2;;
esac
deps=$root/build/deps
mkdir -p "$deps"
fetch() {
  local name=$1 archive=$2 hash=$3 url=$4
  if [[ ! -f "$deps/$archive" ]]; then curl --fail --location --silent --show-error "$url" -o "$deps/$archive.part"; mv "$deps/$archive.part" "$deps/$archive"; fi
  (cd "$deps"; echo "$hash  $archive" | shasum -a 256 -c -)
  if [[ ! -f "$deps/$name/.extracted" ]]; then mkdir -p "$deps/$name"; tar -xf "$deps/$archive" -C "$deps/$name" --strip-components=1; touch "$deps/$name/.extracted"; fi
}
fetch ux ux.tar.gz 168de53ed688f87c4022d79357ce91f9608ad5c53236bff95134d19b88efeb3f https://codeload.github.com/FDH2/UxPlay/tar.gz/df67c212a433cf6dda3676dd40c097900d24e645
fetch plist plist.tar.bz2 7ac42301e896b1ebe3c654634780c82baa7cb70df8554e683ff89f7c2643eb8b https://github.com/libimobiledevice/libplist/releases/download/2.7.0/libplist-2.7.0.tar.bz2
fetch openssl openssl.tar.gz 603f5602e2eef00d77fbd429d34dcd5822bb301757a1bc9cdb24c670f1eb859a https://github.com/openssl/openssl/releases/download/openssl-3.5.9/openssl-3.5.9.tar.gz
b=$root/build/native/$abi
mkdir -p "$b"/{ssl,plist,prefix} "$root/build/package/lib/$abi"
if [[ ! -f "$b/ssl/libcrypto.a" ]]; then
 (cd "$b/ssl" && "$deps/openssl/Configure" "$ot" -D__ANDROID_API__=28 no-shared no-tests no-apps no-docs no-module no-dso no-engine no-ssl no-comp -fPIC && make -j8 build_generated && make -j8 libcrypto.a) >"$b/openssl.log" 2>&1 || { tail -35 "$b/openssl.log"; exit 1; }
fi
if [[ ! -f "$b/prefix/lib/libplist-2.0.a" ]]; then
 (cd "$b/plist" && CC="$triple"'28-clang' CXX="$triple"'28-clang++' AR=llvm-ar RANLIB=llvm-ranlib CFLAGS="-Os -fPIC -ffile-prefix-map=$deps=deps" "$deps/plist/configure" --host="$host" --prefix="$b/prefix" --disable-shared --enable-static --without-cython --without-tests && make -j6 -C libcnary && make -j6 -C src && make -C src install-libLTLIBRARIES) >"$b/plist.log" 2>&1 || { tail -35 "$b/plist.log"; exit 1; }
fi
"$sdk/cmake/3.22.1/bin/cmake" -S native -B "$b/cmake" -G Ninja -DCMAKE_C_FLAGS="--target=${triple}28" -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_ROOT/build/cmake/android.toolchain.cmake" -DANDROID_ABI="$abi" -DANDROID_PLATFORM=android-28 -DCMAKE_BUILD_TYPE=MinSizeRel -DDEPS="$deps" -DPREFIX="$b"
"$sdk/cmake/3.22.1/bin/cmake" --build "$b/cmake"
llvm-strip --strip-unneeded -o "$root/build/package/lib/$abi/libreceiver.so" "$b/cmake/libreceiver.so"

notices="$root/build/notices/licenses"
mkdir -p "$notices"
cp "$root/LICENSE" "$notices/X8Max-Cinema.txt"
cp "$deps/ux/LICENSE" "$notices/UxPlay.txt"
cp "$deps/ux/lib/playfair/LICENSE.md" "$notices/PlayFair.md"
cp "$deps/ux/lib/llhttp/LICENSE-MIT" "$notices/llhttp.txt"
cp "$deps/plist/COPYING.LESSER" "$notices/libplist.txt"
cp "$deps/plist/libcnary/COPYING" "$notices/libcnary.txt"
cp "$deps/openssl/LICENSE.txt" "$notices/OpenSSL.txt"
cp "$deps/openssl/LICENSE.txt" "$notices/Apache-2.0.txt"
cat > "$notices/Android-libraries.txt" <<'NOTICE'
AndroidX Media3, the Android Open Source Project. Apache License 2.0.
https://github.com/androidx/media
ZXing Core, ZXing authors. Apache License 2.0.
https://github.com/zxing/zxing
NOTICE
