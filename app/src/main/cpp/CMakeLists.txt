# Puente JNI con el NDI SDK para Android. Solo se usa si el SDK está presente (ver app/build.gradle.kts).
cmake_minimum_required(VERSION 3.22.1)
project(abp_ndi CXX)

add_library(ndi SHARED IMPORTED)
set_target_properties(ndi PROPERTIES IMPORTED_LOCATION ${NDI_LIB_DIR}/${ANDROID_ABI}/libndi.so)

add_library(abp_ndi SHARED abp_ndi.cpp)
target_compile_features(abp_ndi PRIVATE cxx_std_17)
target_include_directories(abp_ndi PRIVATE ${NDI_INCLUDE_DIR})
target_link_libraries(abp_ndi ndi log)
