# klippy's C helper (klippy/chelper/*.c) as libklipper_chelper.so, built with ndk-build.
# The source list mirrors chelper/__init__.py SOURCE_FILES; check it when Klipper is updated.
# KLIPPER_DIR is passed by Gradle (-PklipperDir).
LOCAL_PATH := $(call my-dir)
include $(CLEAR_VARS)
LOCAL_MODULE := klipper_chelper
CH := $(KLIPPER_DIR)/klippy/chelper
LOCAL_SRC_FILES := $(addprefix $(CH)/,pyhelper.c serialqueue.c stepcompress.c steppersync.c itersolve.c trapq.c \
    pollreactor.c msgblock.c trdispatch.c kin_cartesian.c kin_corexy.c kin_corexz.c kin_delta.c kin_deltesian.c \
    kin_polar.c kin_rotary_delta.c kin_winch.c kin_extruder.c kin_shaper.c kin_idex.c kin_generic.c)
LOCAL_C_INCLUDES := $(CH)
LOCAL_CFLAGS := -O2 -w
LOCAL_LDLIBS := -lm
include $(BUILD_SHARED_LIBRARY)
