# RT Hub: нативные библиотеки
#   hev-socks5-tunnel (MIT) — tun → SOCKS5
#   byedpi (GPLv3)          — локальный SOCKS5 с обходом DPI
ROOT_PATH := $(call my-dir)

include $(ROOT_PATH)/hev-socks5-tunnel/Android.mk

LOCAL_PATH := $(ROOT_PATH)
include $(CLEAR_VARS)
LOCAL_MODULE := byedpi
LOCAL_SRC_FILES := \
    byedpi/packets.c byedpi/main.c byedpi/conev.c byedpi/proxy.c \
    byedpi/desync.c byedpi/mpool.c byedpi/extend.c \
    byedpi-jni.c
LOCAL_C_INCLUDES := $(ROOT_PATH)/byedpi
LOCAL_CFLAGS := -std=c99 -O2 -D_DEFAULT_SOURCE -Dmain=byedpi_main \
    -Wno-unused -Wno-unused-parameter -Wno-sign-compare
LOCAL_LDLIBS := -llog
LOCAL_LDFLAGS := -Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384
include $(BUILD_SHARED_LIBRARY)
