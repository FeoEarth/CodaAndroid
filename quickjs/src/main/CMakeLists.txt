cmake_minimum_required(VERSION 3.22.1)
project(quickjs-android-wrapper)

set(ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../../../third_party/quickjs-wrapper)
set(QUICKJS ${ROOT}/native/quickjs)
file(STRINGS "${QUICKJS}/VERSION" CONFIG_VERSION)
add_definitions(-DCONFIG_VERSION=\"${CONFIG_VERSION}\")

add_library(quickjs-android-wrapper SHARED
        ${ROOT}/native/cpp/quickjs_context_jni.cpp
        ${QUICKJS}/cutils.c
        ${QUICKJS}/dtoa.c
        ${QUICKJS}/libregexp.c
        ${QUICKJS}/libunicode.c
        ${QUICKJS}/quickjs.c)

target_include_directories(quickjs-android-wrapper PRIVATE
        ${ROOT}/native/cpp
        ${QUICKJS})
target_compile_options(quickjs-android-wrapper PRIVATE
        -O2 -fno-strict-aliasing -Wno-unused-parameter -Wno-unused-function -Wno-unused-variable)
target_link_options(quickjs-android-wrapper PRIVATE "-Wl,-z,max-page-size=16384")
