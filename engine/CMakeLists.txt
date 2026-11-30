# U1 Bridge phone slicing engine: Snapmaker Orca v2.4.2 libslic3r + a headless copy of its CLI,
# built for Android with the NDK.
#
#   STAGED_SRC  = output of engine/scripts/stage_sources.sh (patched Snapmaker sources)
#   DEPS_PREFIX = output of engine/scripts/build_deps.sh (<work>/prefix/<abi>)
#
# Target:
#   u1slice   - the desktop CLI's slicing path as an Android executable (same arguments, same
#               outputs); also packaged stripped as libu1slice.so for the APK. Test it over adb
#               against the Docker backend's output.
cmake_minimum_required(VERSION 3.22)
project(u1engine C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(STAGED_SRC "" CACHE PATH "Staged Snapmaker Orca sources")
set(DEPS_PREFIX "" CACHE PATH "Android dependency prefix for this ABI")
if (NOT EXISTS "${STAGED_SRC}/src/libslic3r/Print.cpp")
    message(FATAL_ERROR "STAGED_SRC must point at engine/scripts/stage_sources.sh output")
endif ()
if (NOT EXISTS "${DEPS_PREFIX}/lib/libtbb.a")
    message(FATAL_ERROR "DEPS_PREFIX must point at engine/scripts/build_deps.sh output (<work>/prefix/<abi>)")
endif ()

list(APPEND CMAKE_PREFIX_PATH "${DEPS_PREFIX}")
list(APPEND CMAKE_FIND_ROOT_PATH "${DEPS_PREFIX}")
list(APPEND CMAKE_MODULE_PATH "${STAGED_SRC}/cmake/modules")

# Same switches as a static, GUI-less Snapmaker build.
set(SLIC3R_STATIC 1)
set(SLIC3R_GUI 0)
set(SLIC3R_PCH 0)
set(SLIC3R_ENC_CHECK OFF CACHE BOOL "" FORCE)
set(IS_CROSS_COMPILE ON)
set(BUILD_SHARED_LIBS OFF)
function(encoding_check TARGET)
endfunction()

include("${STAGED_SRC}/version.inc")
add_compile_definitions(
    SLIC3R_VERSION="${SLIC3R_VERSION}"
    SLIC3R_BUILD_ID="${Snapmaker_VERSION}"
    SNAPMAKER_VERSION="${Snapmaker_VERSION}"
    GIT_COMMIT_HASH="e8f1aa06"
    SNAP_LOG_HMAC_SECRET=""
    U1_PHONE_ENGINE=1)

# Warning set from Snapmaker's top-level CMakeLists (Clang branch).
set(CMAKE_CXX_FLAGS "${CMAKE_CXX_FLAGS} -Wall -Wno-reorder")
# Match x86-64 desktop floating point: clang fuses multiply-adds on arm64 by default, which changes
# rounding and therefore toolpaths compared with the desktop CLI.
add_compile_options(-ffp-contract=off)
add_compile_options(-Werror=return-type -Wno-unused-function -Wno-unused-variable
    -Wno-unused-but-set-variable -Wno-unused-label -Wno-unused-local-typedefs -Wno-sign-compare
    -Wno-misleading-indentation -Wno-switch -Wno-ignored-attributes -Wno-deprecated-declarations
    -Wno-error=enum-constexpr-conversion -Wno-enum-constexpr-conversion
    -Wno-missing-template-arg-list-after-template-kw -Wno-vla-cxx-extension)
# 16 KB page alignment (Android 15+ devices).
add_link_options("-Wl,-z,max-page-size=16384")

set(LIBDIR "${STAGED_SRC}/src")
include_directories(SYSTEM "${LIBDIR}")

# --- Boost
set(Boost_USE_STATIC_LIBS ON)
if (POLICY CMP0167)
    cmake_policy(SET CMP0167 NEW)
endif ()
find_package(Boost 1.83.0 CONFIG REQUIRED COMPONENTS system filesystem thread log log_setup locale regex
    chrono atomic date_time iostreams program_options nowide)
add_library(boost_libs INTERFACE)
add_library(boost_headeronly INTERFACE)
target_link_libraries(boost_headeronly INTERFACE Boost::headers)
target_link_libraries(boost_libs INTERFACE boost_headeronly
    Boost::system Boost::filesystem Boost::thread Boost::log Boost::log_setup Boost::locale Boost::regex
    Boost::chrono Boost::atomic Boost::date_time Boost::iostreams Boost::program_options Boost::nowide)
if (NOT TARGET Boost::boost)
    add_library(Boost::boost ALIAS Boost::headers)
endif ()

# --- TBB, OpenSSL, zlib, PNG, JPEG, NLopt, cereal, libnoise, CGAL
set(TBB_STATIC 1)
find_package(TBB CONFIG REQUIRED)
set(OPENSSL_ROOT_DIR "${DEPS_PREFIX}")
set(OPENSSL_USE_STATIC_LIBS TRUE)
find_package(OpenSSL REQUIRED)
find_package(ZLIB REQUIRED)          # NDK sysroot
find_package(PNG REQUIRED)
find_package(JPEG REQUIRED)
find_package(NLopt CONFIG REQUIRED)
find_package(cereal CONFIG REQUIRED)
if (NOT TARGET cereal::cereal)
    add_library(cereal::cereal ALIAS cereal)
endif ()
# libnoise: found by libslic3r/CMakeLists.txt itself
set(CGAL_DO_NOT_WARN_ABOUT_CMAKE_BUILD_TYPE ON CACHE BOOL "" FORCE)
find_package(CGAL CONFIG REQUIRED)
find_package(Threads REQUIRED)

set(EIGEN3_INCLUDE_DIR "${LIBDIR}/../deps_src/eigen/")
include_directories(BEFORE SYSTEM "${EIGEN3_INCLUDE_DIR}")
set(EXPAT_INCLUDE_DIRS "${STAGED_SRC}/deps_src/expat/")
set(EXPAT_LIBRARIES expat)

# Features the phone engine leaves out (STEP/SVG/text via OCCT+Freetype; OBJ colour clustering via
# OpenCV): empty stand-ins so Snapmaker's libslic3r CMakeLists configures unchanged. The sources that
# needed them are replaced by stubs in engine/overlay.
set(OpenCV_DIR "${CMAKE_CURRENT_SOURCE_DIR}/cmake/fake")
add_library(fontconfig INTERFACE)
set(OCCT_LIBS "")
set(FREETYPE_LIBRARIES "")
set(OpenCASCADE_INCLUDE_DIR "")

# --- bundled third-party code (Snapmaker's deps_src), only what libslic3r uses
foreach (d agg ankerl fast_float nanosvg nlohmann admesh clipper expat glu-libtess libigl libnest2d
           mcut miniz qhull qoi semver eigen)
    add_subdirectory("${STAGED_SRC}/deps_src/${d}" "deps_src/${d}")
endforeach ()

# --- libslic3r (Snapmaker's own CMakeLists)
add_subdirectory("${LIBDIR}/libslic3r" libslic3r)
target_sources(libslic3r PRIVATE "${LIBDIR}/slic3r/Utils/ColorSpaceConvert.cpp")
target_link_libraries(libslic3r PRIVATE NLopt::nlopt)

# --- the engine
option(U1_ENGINE_TARGETS "Build the engine library and test executable (OFF = libslic3r only)" ON)
if (NOT U1_ENGINE_TARGETS)
    return()
endif ()
# The CLI itself (patched by engine/patches/0002-cli-headless.patch), the headless plate list and
# the two GUI helpers it calls, linked into one executable. The app runs it as a child process:
# same arguments and outputs as the desktop CLI, crash isolation, a hard timeout, memory returned
# after every slice. It is named lib*.so so Android installs it into the app's native library
# directory, the one place an app may execute its own binaries from (Android 10+).
add_executable(u1slice
    src/main.cpp
    "${LIBDIR}/Snapmaker_Orca.cpp"
    src/headless/PartPlate.cpp
    src/headless/GuiStubs.cpp)
target_include_directories(u1slice BEFORE PRIVATE
    "${CMAKE_CURRENT_SOURCE_DIR}/src/headless/include"
    "${LIBDIR}")
target_link_libraries(u1slice PRIVATE libslic3r cereal::cereal boost_libs Threads::Threads log)
set_target_properties(u1slice PROPERTIES OUTPUT_NAME "u1slice" SUFFIX "")
add_custom_command(TARGET u1slice POST_BUILD
    COMMAND ${CMAKE_STRIP} --strip-unneeded -o "${CMAKE_CURRENT_BINARY_DIR}/libu1slice.so" "$<TARGET_FILE:u1slice>"
    COMMENT "Packaging stripped u1slice as libu1slice.so")
