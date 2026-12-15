cmake_minimum_required(VERSION 3.22.1)
project(quickjs-java-wrapper)
set(CMAKE_CXX_STANDARD 11)

set(ROOT ${CMAKE_CURRENT_SOURCE_DIR}/../../third_party/quickjs-wrapper)
set(QUICKJS ${ROOT}/native/quickjs)
file(STRINGS "${QUICKJS}/VERSION" CONFIG_VERSION)
add_definitions(-DCONFIG_VERSION=\"${CONFIG_VERSION}\")

add_library(quickjs-java-wrapper SHARED
        ${ROOT}/native/cpp/quickjs_context_jni.cpp
        ${QUICKJS}/cutils.c
        ${QUICKJS}/dtoa.c
        ${QUICKJS}/libregexp.c
        ${QUICKJS}/libunicode.c
        ${QUICKJS}/quickjs.c)

target_include_directories(quickjs-java-wrapper PRIVATE
        ${ROOT}/native/cpp
        ${QUICKJS}
        $ENV{JAVA_HOME}/include
        $ENV{JAVA_HOME}/include/linux)
target_compile_options(quickjs-java-wrapper PRIVATE
        -O2 -fno-strict-aliasing -Wno-unused-parameter -Wno-unused-function -Wno-unused-variable)
