cmake_minimum_required(VERSION 3.22.1)
project(vision_prep LANGUAGES CXX)

add_library(vision_prep SHARED vision_prep.cpp)
target_compile_features(vision_prep PRIVATE cxx_std_17)
target_compile_options(vision_prep PRIVATE -O3 -Wall -Wextra -Wno-unused-parameter)
target_link_options(vision_prep PRIVATE "-Wl,-z,max-page-size=16384")
