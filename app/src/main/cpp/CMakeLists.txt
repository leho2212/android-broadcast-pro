# Código nativo de la app.
# - abp_omt: códec VMX (libvmx, MIT, en third_party/libvmx) para la salida OMT. Siempre, en arm64-v8a y x86_64.
# - abp_ndi: puente con el NDI SDK. Solo si el SDK está presente (ver app/build.gradle.kts).
cmake_minimum_required(VERSION 3.22.1)
project(abp_native CXX)
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

set(VMX_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../../third_party/libvmx/src)
if(ANDROID_ABI STREQUAL "arm64-v8a")
    add_library(vmx STATIC ${VMX_DIR}/vmxcodec.cpp ${VMX_DIR}/vmxcodec_arm.cpp)
elseif(ANDROID_ABI STREQUAL "x86_64")
    add_library(vmx STATIC ${VMX_DIR}/vmxcodec.cpp ${VMX_DIR}/vmxcodec_x86.cpp ${VMX_DIR}/vmxcodec_avx2.cpp)
    # Opciones de build/buildlinuxx64.sh de libvmx. LZCNT/BMI son obligatorias (la app las comprueba en /proc/cpuinfo);
    # AVX2 solo en vmxcodec_avx2.cpp, que libvmx usa únicamente si la CPU lo admite (__builtin_cpu_supports).
    target_compile_options(vmx PRIVATE -mlzcnt -mbmi)
    set_source_files_properties(${VMX_DIR}/vmxcodec_avx2.cpp PROPERTIES COMPILE_OPTIONS "-mavx2")
endif()
if(TARGET vmx)
    target_compile_options(vmx PRIVATE -O3 -fdeclspec -fPIC -Wno-everything)
    target_include_directories(vmx PUBLIC ${VMX_DIR})
    add_library(abp_omt SHARED abp_omt.cpp)
    target_compile_options(abp_omt PRIVATE -O2 -fdeclspec)
    target_link_libraries(abp_omt vmx log)
endif()

if(DEFINED NDI_INCLUDE_DIR AND DEFINED NDI_LIB_DIR AND EXISTS ${NDI_LIB_DIR}/${ANDROID_ABI}/libndi.so)
    add_library(ndi SHARED IMPORTED)
    set_target_properties(ndi PROPERTIES IMPORTED_LOCATION ${NDI_LIB_DIR}/${ANDROID_ABI}/libndi.so)
    add_library(abp_ndi SHARED abp_ndi.cpp)
    target_include_directories(abp_ndi PRIVATE ${NDI_INCLUDE_DIR})
    target_link_libraries(abp_ndi ndi log)
endif()
