cmake_minimum_required(VERSION 3.22.1)
project(frame_ring C)

add_library(frame_ring SHARED
  frame_ring.c
  frame_ring_jni.c
)

find_library(log-lib log)
target_link_libraries(frame_ring ${log-lib})
