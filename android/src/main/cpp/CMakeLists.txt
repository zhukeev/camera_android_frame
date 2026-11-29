cmake_minimum_required(VERSION 3.22.1)
project(frame_bus LANGUAGES C)

add_library(frame_bus SHARED frame_bus_jni.c)
