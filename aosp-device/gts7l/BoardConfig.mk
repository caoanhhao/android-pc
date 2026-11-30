# Board config for gts7l: Samsung Galaxy Tab S7 LTE (SM-T875), Snapdragon 865+ (kona, SM8250),
# booted by Samsung's ABL (docs/gts7l.md). No Cuttlefish board underneath.

PC_DEVICE_DIR := device/android-pc/pc_x86_64
GTS7L_DEVICE_DIR := $(PC_DEVICE_DIR)/gts7l

# Kryo 585: Cortex-A77 big cores and A55 little ones (ARMv8.2-A with dot product). 64-bit only.
TARGET_ARCH := arm64
TARGET_ARCH_VARIANT := armv8-2a-dotprod
TARGET_CPU_ABI := arm64-v8a
TARGET_CPU_VARIANT := cortex-a76
TARGET_2ND_ARCH :=
TARGET_2ND_ARCH_VARIANT :=
TARGET_2ND_CPU_ABI :=
TARGET_2ND_CPU_VARIANT :=
AUDIOSERVER_MULTILIB := first

TARGET_BOARD_PLATFORM := kona
TARGET_BOOTLOADER_BOARD_NAME := kona
TARGET_NO_BOOTLOADER := true
# No Android recovery: tools/gts7l-image.sh puts the bring-up image there (docs/gts7l.md §15).
TARGET_NO_RECOVERY := true

# DTB from tools/gts7l-kernel.sh (out/gts7l/, copied to device/android-pc/gts7l-kernel by
# tools/aosp-device-link.sh); the kernel itself is a PRODUCT_COPY_FILES entry in aosp_gts7l.mk,
# the modules the gts7l_kernel_modules package there (kernel/modules.bp). Not
# BOARD_VENDOR_KERNEL_MODULES: the Soong-only build installs those only in a vendor_dlkm
# partition, which gts7l does not have, and dropped them from /vendor.
GTS7L_KERNEL_DIR := device/android-pc/gts7l-kernel

# Boot image: header v2 like the stock boot.img (docs/gts7l-inventory.md): kernel, the generic
# ramdisk with first-stage init and fstab.gts7l, and the DTB in its own section; stock base,
# page size and offsets. The boot partition is 71303168 bytes. The Soong-only build's
# boot.img (fsgen) ignores BOARD_MKBOOTIMG_ARGS, so tools/gts7l-image.sh (S4) packs the
# flashable boot.img with them, the gts7l DTB as the dtb section.
BOARD_BOOT_HEADER_VERSION := 2
BOARD_BOOTIMAGE_PARTITION_SIZE := 71303168
BOARD_KERNEL_BASE := 0x00000000
BOARD_KERNEL_PAGESIZE := 4096
BOARD_MKBOOTIMG_ARGS += \
    --kernel_offset 0x00008000 \
    --ramdisk_offset 0x02000000 \
    --tags_offset 0x01e00000 \
    --dtb_offset 0x01f00000
ifneq (,$(wildcard $(GTS7L_KERNEL_DIR)/dtb/*.dtb))
BOARD_INCLUDE_DTB_IN_BOOTIMG := true
BOARD_PREBUILT_DTBIMAGE_DIR := $(GTS7L_KERNEL_DIR)/dtb
endif
# androidboot.boot_devices: the UFS controller's platform device on mainline, for the
# /dev/block/by-name links. fstab_suffix: ABL may pass its own androidboot.hardware (qcom).
# firmware_class.path: the gts7l_fw firmware tree (firmware/init.gts7l.firmware.rc, which
# also sets it at early-init in case the kernel's forced built-in command line differs).
# usbcontroller: the DWC3 core for the USB gadget (sys.usb.controller); stock passes
# a600000.dwc3, mainline names the device a600000.usb.
# init_fatal_reboot_target: an init failure reboots into recovery, which holds the bring-up
# shell (docs/gts7l.md §15). UFS and DWC3 names checked on the running kernel (S6).
# The kernel forces its built-in command line (CONFIG_CMDLINE_FORCE, gts7l.fragment), which
# carries the same androidboot values; this one documents them and is checked by
# tools/gts7l-image.sh against the built-in one.
BOARD_KERNEL_CMDLINE := \
    androidboot.boot_devices=soc@0/1d84000.ufshc \
    androidboot.fstab_suffix=gts7l \
    androidboot.hardware=gts7l \
    androidboot.init_fatal_reboot_target=recovery \
    androidboot.usbcontroller=a600000.usb \
    firmware_class.path=/mnt/vendor/firmware
# Bring-up: our vendor policy is new and untested on hardware, so SELinux starts permissive
# until the first boots have shown the denials. TODO(S7): set to false.
GTS7L_SELINUX_PERMISSIVE ?= true
ifeq ($(GTS7L_SELINUX_PERMISSIVE),true)
BOARD_KERNEL_CMDLINE += androidboot.selinux=permissive
endif

# Wi-Fi: QCA6390 on ath11k (nl80211). wpa_supplicant and hostapd come from AOSP's generic
# com.android.hardware.wpa_supplicant APEX, which BOARD_HOSTAPD_DRIVER enables. ath11k needs
# no vendor commands, but wpa_supplicant built with the stub library has no driver_cmd, so
# "COUNTRY xx" failed and the framework never got a Wi-Fi country code; lib_driver_cmd_pc
# (hals/wifi/driver_cmd) turns it into the nl80211 regulatory hint (docs/gts7l.md §23).
BOARD_WPA_SUPPLICANT_DRIVER := NL80211
BOARD_WPA_SUPPLICANT_PRIVATE_LIB := lib_driver_cmd_pc
BOARD_HOSTAPD_DRIVER := NL80211
WPA_SUPPLICANT_VERSION := VER_0_8_X
WIFI_FEATURE_SUPPLICANT_11AX := true
WIFI_FEATURE_HOSTAPD_11AX := true

# Partitions: non-A/B, with the stock UFS layout. super (sda29) holds the logical partitions;
# the stock odm is not used (odm files go to vendor/odm).
TARGET_USERIMAGES_USE_EXT4 := true
TARGET_USERIMAGES_USE_F2FS := true
BOARD_FLASH_BLOCK_SIZE := 131072
BOARD_USES_METADATA_PARTITION := true
BOARD_SYSTEMIMAGE_FILE_SYSTEM_TYPE := ext4
BOARD_USES_SYSTEM_EXTIMAGE := true
BOARD_SYSTEM_EXTIMAGE_FILE_SYSTEM_TYPE := ext4
BOARD_USES_PRODUCTIMAGE := true
BOARD_PRODUCTIMAGE_FILE_SYSTEM_TYPE := ext4
BOARD_USES_VENDORIMAGE := true
BOARD_VENDORIMAGE_FILE_SYSTEM_TYPE := ext4
TARGET_COPY_OUT_SYSTEM_EXT := system_ext
TARGET_COPY_OUT_PRODUCT := product
TARGET_COPY_OUT_VENDOR := vendor
# userdata is formatted on the tablet at first boot (fstab.gts7l formattable), never written by
# an update.
BOARD_USERDATAIMAGE_FILE_SYSTEM_TYPE := f2fs

# super (sda29): 10171187200 bytes, two metadata slots (non-A/B), one group of at most
# 10166992896 bytes, as in the stock layout (stock: qti_dynamic_partitions with system,
# vendor, product, odm).
BOARD_SUPER_PARTITION_SIZE := 10171187200
BOARD_SUPER_PARTITION_METADATA_DEVICE := super
BOARD_SUPER_PARTITION_GROUPS := gts7l_dynamic_partitions
BOARD_GTS7L_DYNAMIC_PARTITIONS_SIZE := 10166992896
BOARD_GTS7L_DYNAMIC_PARTITIONS_PARTITION_LIST := system system_ext product vendor

# Verified boot stays off: the unlocked ABL ignores it, and S4 flashes a vbmeta with
# verification disabled (docs/gts7l.md §8).
BOARD_AVB_ENABLE := false

# SELinux: the shared te_macros, the tablet's own policy, then one directory per HAL in
# hals.list. The hypr shell's system_ext policy as on the PC.
include $(GTS7L_DEVICE_DIR)/hals.mk
BOARD_VENDOR_SEPOLICY_DIRS += \
    $(PC_DEVICE_DIR)/sepolicy/vendor \
    $(GTS7L_DEVICE_DIR)/sepolicy \
    $(GTS7L_DEVICE_DIR)/sensors/sepolicy \
    $(foreach hal,$(GTS7L_HALS),$(wildcard $(PC_DEVICE_DIR)/hals/$(hal)/sepolicy))
SYSTEM_EXT_PRIVATE_SEPOLICY_DIRS += \
    $(PC_DEVICE_DIR)/hypr/sepolicy \
    $(PC_DEVICE_DIR)/hypr/HyprTop/sepolicy \
    $(PC_DEVICE_DIR)/hals/health/sepolicy-system_ext/private
# The user's charge limit (Settings > Desktop -> health HAL), docs/gts7l-charge-policy.md.
SYSTEM_EXT_PUBLIC_SEPOLICY_DIRS += $(PC_DEVICE_DIR)/hals/health/sepolicy-system_ext/public
