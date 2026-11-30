# Stand-in so Snapmaker's libslic3r CMakeLists configures without OpenCV. Nothing in the phone
# engine's source set includes OpenCV (only ObjColorUtils.hpp does, and nothing includes that).
set(OpenCV_FOUND TRUE)
set(OpenCV_VERSION 4.0.0)
if (NOT TARGET opencv_world)
    add_library(opencv_world INTERFACE IMPORTED GLOBAL)
endif ()
