LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := tx_metadata_key
LOCAL_SRC_FILES := tx_metadata_key.c
LOCAL_CFLAGS := -Wall -Wextra -Werror
LOCAL_LDLIBS := -ldl
include $(BUILD_SHARED_LIBRARY)
