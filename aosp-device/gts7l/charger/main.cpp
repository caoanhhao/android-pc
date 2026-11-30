// Off-mode charger for gts7l: AOSP's default health service in charger mode only
// (hardware/interfaces/health/aidl/default/main.cpp without the normal-mode path).

#include <android-base/logging.h>
#include <android/binder_interface_utils.h>
#include <health-impl/ChargerUtils.h>
#include <health-impl/Health.h>
#include <health/utils.h>

using aidl::android::hardware::health::Health;
using aidl::android::hardware::health::charger::ChargerCallback;
using aidl::android::hardware::health::charger::ChargerModeMain;

int main() {
    auto config = std::make_unique<healthd_config>();
    ::android::hardware::health::InitHealthdConfig(config.get());
    auto binder = ndk::SharedRefBase::make<Health>("default", std::move(config));
    return ChargerModeMain(binder, std::make_shared<ChargerCallback>(binder));
}
