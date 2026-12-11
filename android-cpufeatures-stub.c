// 为 Node 交叉编译的 zlib 提供 android_getCpuFeatures() 实现。
//
// zlib 的 cpu_features.c 在 ARMV8_OS_ANDROID 下调用 android_getCpuFeatures()
// 读取 ARM 特性（CRC32/PMULL），但 Node 的 gyp 只加了头文件路径、没链接 NDK 的
// cpu-features 实现。该 API 在 NDK r21+ 已废弃，推荐 getauxval(AT_HWCAP)。
// 这里用 getauxval 提供等价实现，返回值位布局与 android_getCpuFeatures 的
// ANDROID_CPU_ARM64_FEATURE_* 一致（HWCAP_* 位）。

#include <stdint.h>
#include <sys/auxv.h>

uint64_t android_getCpuFeatures(void) {
    return (uint64_t)getauxval(AT_HWCAP);
}

uint64_t android_getCpuCount(void) {
    return 1;
}

uint32_t android_getCpuFamily(void) {
    return 0;
}
