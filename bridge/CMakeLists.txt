cmake_minimum_required(VERSION 3.20)
project(fwbridge CXX)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# shortcut: the Latewarp wrapper and the NGX SDK come straight from the warp-lab checkout next door
# (warp-lab/build.bat fetched the SDK). Vendor them into this folder once the mod has its own repo.
set(WARPLAB_DIR "${CMAKE_SOURCE_DIR}/../warp-lab" CACHE PATH "reflex2-warp-lab checkout")
set(NGX_DIR "${WARPLAB_DIR}/deps/Streamline/external/ngx-sdk")
if(NOT EXISTS "${NGX_DIR}/include/nvsdk_ngx.h")
    message(FATAL_ERROR "NGX SDK not found under ${NGX_DIR}. Run warp-lab\\build.bat once.")
endif()

add_library(fwbridge SHARED src/fwbridge.cpp "${WARPLAB_DIR}/src/latewarp.cpp")
target_include_directories(fwbridge PRIVATE src "${WARPLAB_DIR}/src" "${NGX_DIR}/include" "${WARPLAB_DIR}/deps/Streamline/include")
target_compile_definitions(fwbridge PRIVATE UNICODE _UNICODE _CRT_SECURE_NO_WARNINGS NOMINMAX)
target_link_libraries(fwbridge PRIVATE d3d12 dxgi "${NGX_DIR}/lib/Windows_x86_64/nvsdk_ngx_d.lib")

add_executable(fwbridge_roundtrip test/roundtrip.cpp)
target_include_directories(fwbridge_roundtrip PRIVATE src)
target_link_libraries(fwbridge_roundtrip PRIVATE fwbridge opengl32 gdi32 user32)

# FG0: DLSS Frame Generation through Streamline from the user's THE FINALS install (headers: public Streamline SDK).
set(SL_DIR "${WARPLAB_DIR}/deps/Streamline")
add_executable(fwbridge_fg0 test/fg0.cpp)
target_include_directories(fwbridge_fg0 PRIVATE "${SL_DIR}/include")
target_compile_definitions(fwbridge_fg0 PRIVATE UNICODE _UNICODE NOMINMAX)
target_link_libraries(fwbridge_fg0 PRIVATE dxgi d3d12 user32)
