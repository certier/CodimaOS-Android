cmake_minimum_required(VERSION 3.22.1)
project(codimausb C)

add_library(
    codimausb
    SHARED
    codima_usb.c
)

find_library(log-lib log)

target_link_libraries(
    codimausb
    ${log-lib}
)
