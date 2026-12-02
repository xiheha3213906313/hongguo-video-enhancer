LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := hongguosr_window
LOCAL_SRC_FILES := window.c
LOCAL_LDLIBS := -landroid
include $(BUILD_SHARED_LIBRARY)
