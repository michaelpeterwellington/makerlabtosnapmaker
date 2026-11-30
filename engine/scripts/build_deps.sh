#!/usr/bin/env bash
# Cross-compile the slicing engine's third-party dependencies for Android (arm64-v8a).
#
#   engine/scripts/build_deps.sh <work-dir>
#
# Versions, URLs and SHA-256 hashes are the ones Snapmaker Orca v2.4.2 pins in deps/*.cmake,
# so the phone engine links the same library versions as the desktop/Docker CLI.
# Output: <work-dir>/prefix/arm64-v8a/{include,lib}
# Needs: Android SDK with ndk;28.2.13676358 and cmake;3.31.6 (sdkmanager), curl, unzip, perl, make.
set -euo pipefail

WORK="${1:?usage: build_deps.sh <work-dir>}"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
NDK="${ANDROID_NDK:-$SDK/ndk/28.2.13676358}"
CMAKE_DIR="$SDK/cmake/3.31.6/bin"
ABI=arm64-v8a
API=29
JOBS="${JOBS:-$(sysctl -n hw.ncpu 2>/dev/null || nproc)}"
export PATH="$CMAKE_DIR:$PATH"

DL="$WORK/downloads"; SRC="$WORK/src"; BLD="$WORK/build"; PREFIX="$WORK/prefix/$ABI"
mkdir -p "$DL" "$SRC" "$BLD" "$PREFIX"

TC=(-G Ninja -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake"
    -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-$API -DANDROID_STL=c++_static
    -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON
    -DCMAKE_INSTALL_PREFIX="$PREFIX" -DCMAKE_PREFIX_PATH="$PREFIX"
    -DCMAKE_FIND_ROOT_PATH="$PREFIX" -DBUILD_SHARED_LIBS=OFF -DBUILD_TESTING=OFF)

fetch() {  # name url sha256 -> unpacked dir in $SRC/<name>
  local name=$1 url=$2 sha=$3 file="$DL/$(basename "$2")"
  [ -f "$file" ] || curl -fL --retry 3 -o "$file" "$url"
  local got; got=$(shasum -a 256 "$file" | cut -d' ' -f1)
  if [ "$(echo "$got" | tr A-F a-f)" != "$(echo "$sha" | tr A-F a-f)" ]; then
    echo "SHA-256 mismatch for $file: $got" >&2; exit 1
  fi
  if [ ! -d "$SRC/$name" ]; then
    local tmp="$SRC/.tmp-$name"; mkdir -p "$tmp"
    case "$file" in *.zip) unzip -q "$file" -d "$tmp" ;; *) tar -xf "$file" -C "$tmp" ;; esac
    mv "$tmp"/* "$SRC/$name"; rmdir "$tmp"
  fi
}

done_mark() { [ -f "$BLD/$1.done" ]; }
mark() { touch "$BLD/$1.done"; echo "--- $1 installed"; }

cmake_dep() {  # name srcdir [cmake args...]
  local name=$1 dir=$2; shift 2
  done_mark "$name" && return 0
  cmake -S "$dir" -B "$BLD/$name" "${TC[@]}" "$@"
  cmake --build "$BLD/$name" -j "$JOBS"
  cmake --install "$BLD/$name"
  mark "$name"
}

# --- Boost 1.84 (CMake build; same exclusions as Snapmaker, plus ones that don't apply on Android)
fetch boost https://github.com/boostorg/boost/releases/download/boost-1.84.0/boost-1.84.0.tar.gz \
  4d27e9efed0f6f152dc28db6430b9d3dfb40c0345da7342eaa5a987dde57bd95
cmake_dep boost "$SRC/boost" \
  "-DBOOST_EXCLUDE_LIBRARIES=contract;fiber;numpy;stacktrace;wave;test;python;mpi;graph_parallel;cobalt;context;coroutine;log" \
  -DBOOST_LOCALE_ENABLE_ICU=OFF -DBOOST_LOCALE_ENABLE_ICONV=OFF -DBOOST_LOCALE_ENABLE_POSIX=OFF -DBOOST_LOCALE_ENABLE_STD=ON \
  -DBOOST_IOSTREAMS_ENABLE_BZIP2=OFF -DBOOST_IOSTREAMS_ENABLE_LZMA=OFF -DBOOST_IOSTREAMS_ENABLE_ZSTD=OFF \
  -DBOOST_IOSTREAMS_ENABLE_ZLIB=ON

# Boost.Log separately: it builds fine on Android but needs a couple of feature switches.
cmake_dep boost_log "$SRC/boost" \
  "-DBOOST_INCLUDE_LIBRARIES=log" -DBOOST_LOG_WITHOUT_SYSLOG=ON -DBOOST_LOG_WITHOUT_EVENT_LOG=ON \
  -DBOOST_LOCALE_ENABLE_ICU=OFF -DBOOST_LOCALE_ENABLE_ICONV=OFF -DBOOST_LOCALE_ENABLE_POSIX=OFF \
  -DBOOST_IOSTREAMS_ENABLE_BZIP2=OFF -DBOOST_IOSTREAMS_ENABLE_LZMA=OFF -DBOOST_IOSTREAMS_ENABLE_ZSTD=OFF

# --- oneTBB 2021.5
fetch tbb https://github.com/oneapi-src/oneTBB/archive/refs/tags/v2021.5.0.zip \
  83ea786c964a384dd72534f9854b419716f412f9d43c0be88d41874763e7bb47
# 2021.5 strips "-Werror" as a substring, turning the NDK's -Werror=format-security into a bogus
# "=format-security" argument. Drop that removal (TBB_STRICT=OFF already avoids adding -Werror).
sed -i.orig 's/^    tbb_remove_compile_flag(-Werror)$/    # (removed for Android NDK flags)/' "$SRC/tbb/cmake/compilers/Clang.cmake"
cmake_dep tbb "$SRC/tbb" -DTBB_BUILD_SHARED=OFF -DTBB_TEST=OFF -DTBB_STRICT=OFF -DTBB_EXAMPLES=OFF

# --- GMP 6.2.1 and MPFR 4.2.2 (CGAL exact kernels used by mesh booleans)
HOST_TAG=darwin-x86_64; [ "$(uname)" = Linux ] && HOST_TAG=linux-x86_64
TOOLBIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
autotools_env() {
  export CC="$TOOLBIN/aarch64-linux-android$API-clang" CXX="$TOOLBIN/aarch64-linux-android$API-clang++"
  export AR="$TOOLBIN/llvm-ar" RANLIB="$TOOLBIN/llvm-ranlib" STRIP="$TOOLBIN/llvm-strip" NM="$TOOLBIN/llvm-nm"
  export CFLAGS="-O2 -fPIC" CXXFLAGS="-O2 -fPIC"
}
fetch gmp https://gmplib.org/download/gmp/gmp-6.2.1.tar.bz2 \
  eae9326beb4158c386e39a356818031bd28f3124cf915f8c5b1dc4c7a36b4d7c
if ! done_mark gmp; then
  ( cd "$SRC/gmp" && autotools_env
    ./configure --host=aarch64-linux-android --prefix="$PREFIX" --enable-shared=no --enable-static=yes --enable-cxx=yes
    make -j "$JOBS" && make install )
  mark gmp
fi
fetch mpfr https://www.mpfr.org/mpfr-4.2.2/mpfr-4.2.2.tar.bz2 \
  9ad62c7dc910303cd384ff8f1f4767a655124980bb6d8650fe62c815a231bb7b
if ! done_mark mpfr; then
  ( cd "$SRC/mpfr" && autotools_env
    ./configure --host=aarch64-linux-android --prefix="$PREFIX" --enable-shared=no --enable-static=yes --with-gmp="$PREFIX"
    make -j "$JOBS" && make install )
  mark mpfr
fi

# --- CGAL 5.4 (header-only)
fetch cgal https://github.com/CGAL/cgal/archive/refs/tags/v5.4.zip \
  d7605e0a5a5ca17da7547592f6f6e4a59430a0bc861948974254d0de43eab4c0
if ! done_mark cgal; then
  SNAP_DEPS="${SNAP_DEPS:-}"
  if [ -n "$SNAP_DEPS" ] && [ ! -f "$SRC/cgal/.patched" ]; then
    (cd "$SRC/cgal" && git apply --ignore-space-change --whitespace=fix "$SNAP_DEPS/CGAL/0001-clang19.patch" && touch .patched)
  fi
  cmake_dep cgal "$SRC/cgal" -DWITH_CGAL_Qt5=OFF -DWITH_CGAL_ImageIO=OFF
fi

# --- libpng 1.6.35 (zlib comes from the NDK sysroot)
fetch libpng https://github.com/glennrp/libpng/archive/refs/tags/v1.6.35.tar.gz \
  6d59d6a154ccbb772ec11772cb8f8beb0d382b61e7ccc62435bf7311c9f4b210
cmake_dep libpng "$SRC/libpng" -DPNG_SHARED=OFF -DPNG_STATIC=ON -DPNG_TESTS=OFF -DPNG_ARM_NEON=off -DSKIP_INSTALL_EXECUTABLES=ON -DSKIP_INSTALL_PROGRAMS=ON

# --- libjpeg-turbo 3.0.1
fetch jpeg https://github.com/libjpeg-turbo/libjpeg-turbo/archive/refs/tags/3.0.1.zip \
  d6d99e693366bc03897677650e8b2dfa76b5d6c54e2c9e70c03f0af821b0a52f
cmake_dep jpeg "$SRC/jpeg" -DENABLE_SHARED=OFF -DENABLE_STATIC=ON -DWITH_TURBOJPEG=OFF

# --- NLopt 2.5.0
fetch nlopt https://github.com/stevengj/nlopt/archive/v2.5.0.tar.gz \
  c6dd7a5701fff8ad5ebb45a3dc8e757e61d52658de3918e38bab233e7fd3b4ae
cmake_dep nlopt "$SRC/nlopt" -DNLOPT_PYTHON=OFF -DNLOPT_OCTAVE=OFF -DNLOPT_MATLAB=OFF -DNLOPT_GUILE=OFF -DNLOPT_SWIG=OFF -DNLOPT_TESTS=OFF -DNLOPT_CXX=OFF

# --- libnoise (Orca fork, 1.0)
fetch libnoise https://github.com/SoftFever/Orca-deps-libnoise/archive/refs/tags/1.0.zip \
  96ffd6cc47898dd8147aab53d7d1b1911b507d9dbaecd5613ca2649468afd8b6
cmake_dep libnoise "$SRC/libnoise" -DBUILD_SHARED_LIBS=OFF -DLIBNOISE_BUILD_STATIC=ON

# --- cereal 1.3.0 (header-only)
fetch cereal https://github.com/USCiLab/cereal/archive/refs/tags/v1.3.0.zip \
  71642cb54658e98c8f07a0f0d08bf9766f1c3771496936f6014169d3726d9657
cmake_dep cereal "$SRC/cereal" -DJUST_INSTALL_CEREAL=ON -DSKIP_PERFORMANCE_COMPARISON=ON

# --- OpenSSL 3.5.7 (libcrypto only: libslic3r uses EVP digests for file hashes)
fetch openssl https://github.com/openssl/openssl/releases/download/openssl-3.5.7/openssl-3.5.7.tar.gz \
  A8C0D28A529CA480F9F36CF5792E2CD21984552A3C8E4AA11A24AA31AEAC98E8
if ! done_mark openssl; then
  HOST_TAG=darwin-x86_64; [ "$(uname)" = Linux ] && HOST_TAG=linux-x86_64
  ( cd "$SRC/openssl"
    export ANDROID_NDK_ROOT="$NDK" PATH="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin:$PATH"
    ./Configure android-arm64 -D__ANDROID_API__=$API no-shared no-tests no-apps no-docs no-engine no-ui-console \
      --prefix="$PREFIX" --libdir=lib
    make -j "$JOBS" build_libs
    make install_dev )
  mark openssl
fi

echo "All dependencies installed under $PREFIX"
