// WFly Native 隐藏层（只在微信进程的模块作用域内加载）
// 职责：
//   1. 拦截 libc 系统属性读取，隐藏 ADB / USB 调试相关特征。
//   2. 拦截 libc 文件探测，隐藏 su / Magisk / LSPosed 等 root 路径。
// 所有 Hook 必须失败放行（fail-open），不能影响微信正常运行。

#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <sys/system_properties.h>

#include <atomic>
#include <cerrno>
#include <cstdarg>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <fcntl.h>
#include <sys/stat.h>
#include <sys/types.h>
#include <unistd.h>

#define LOG_TAG "WFly-Native"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

namespace {

// ── ShadowHook 运行时 ABI（dlopen libshadowhook.so，避免 CMake Prefab 依赖）──

using ShadowhookMode = int;
constexpr ShadowhookMode kShadowhookModeUnique = 1;  // SHADOWHOOK_MODE_UNIQUE

using ShadowhookInitFn = int (*)(ShadowhookMode, bool);
using ShadowhookGetErrnoFn = int (*)();
using ShadowhookToErrmsgFn = const char* (*)(int);
using ShadowhookHookSymNameFn = void* (*)(const char*, const char*, void*, void**);
using ShadowhookGetVersionFn = const char* (*)();

struct ShadowhookApi {
    ShadowhookInitFn init = nullptr;
    ShadowhookGetErrnoFn get_errno = nullptr;
    ShadowhookToErrmsgFn to_errmsg = nullptr;
    ShadowhookHookSymNameFn hook_sym_name = nullptr;
    ShadowhookGetVersionFn get_version = nullptr;
};

ShadowhookApi g_shadowhook;

bool load_shadowhook() {
    void* handle = dlopen("libshadowhook.so", RTLD_NOW | RTLD_GLOBAL);
    if (handle == nullptr) {
        LOGW("dlopen libshadowhook.so failed: %s", dlerror());
        return false;
    }
    g_shadowhook.init = reinterpret_cast<ShadowhookInitFn>(dlsym(handle, "shadowhook_init"));
    g_shadowhook.get_errno =
        reinterpret_cast<ShadowhookGetErrnoFn>(dlsym(handle, "shadowhook_get_errno"));
    g_shadowhook.to_errmsg =
        reinterpret_cast<ShadowhookToErrmsgFn>(dlsym(handle, "shadowhook_to_errmsg"));
    g_shadowhook.hook_sym_name =
        reinterpret_cast<ShadowhookHookSymNameFn>(dlsym(handle, "shadowhook_hook_sym_name"));
    g_shadowhook.get_version =
        reinterpret_cast<ShadowhookGetVersionFn>(dlsym(handle, "shadowhook_get_version"));
    if (g_shadowhook.init == nullptr || g_shadowhook.get_errno == nullptr ||
        g_shadowhook.to_errmsg == nullptr || g_shadowhook.hook_sym_name == nullptr ||
        g_shadowhook.get_version == nullptr) {
        LOGW("libshadowhook.so missing required symbols");
        return false;
    }
    return true;
}

// ── 系统属性隐藏 ────────────────────────────────────────────────────────────

struct SensitiveProp {
    const char* name;
    const char* mask;  // 返回给调用方的伪装值；空串表示属性为空
};

constexpr SensitiveProp kSensitiveProps[] = {
    // USB / ADB 服务状态
    {"init.svc.adbd", "stopped"},
    {"sys.usb.state", "mtp"},
    {"sys.usb.config", "mtp"},
    {"persist.sys.usb.config", "mtp"},
    {"persist.sys.usb.reboot.func", "mtp"},
    {"sys.usb.ffs.ready", "0"},
    // 调试 / ADB 端口
    {"ro.debuggable", "0"},
    {"service.adb.root", "0"},
    {"service.adb.tcp.port", ""},
    {"persist.adb.tcp.port", ""},
};

constexpr int kPropCount = static_cast<int>(sizeof(kSensitiveProps) / sizeof(kSensitiveProps[0]));
std::uint8_t g_prop_hit_logged[kPropCount] = {};

using PropGetFn = int (*)(const char*, char*);
using PropReadCallbackFn = void (*)(void*, const char*, const char*, std::uint32_t);
using PropReadCallbackApiFn = void (*)(const prop_info*, PropReadCallbackFn, void*);

PropGetFn g_orig_prop_get = nullptr;
PropReadCallbackApiFn g_orig_prop_read_callback = nullptr;
std::atomic<bool> g_installed{false};

int find_sensitive_index(const char* name) {
    if (name == nullptr) return -1;
    for (int i = 0; i < kPropCount; ++i) {
        if (std::strcmp(name, kSensitiveProps[i].name) == 0) return i;
    }
    return -1;
}

void log_prop_hit_once(int index, const char* name, const char* mask) {
    if (index < 0 || index >= kPropCount) return;
    if (__atomic_exchange_n(&g_prop_hit_logged[index], 1, __ATOMIC_RELAXED) != 0) return;
    LOGI("masked prop %s -> '%s'", name, mask != nullptr ? mask : "");
}

int write_masked_value(const char* mask, char* value) {
    if (value == nullptr) return 0;
    if (mask == nullptr) mask = "";
    std::size_t len = std::strlen(mask);
    if (len >= PROP_VALUE_MAX) len = PROP_VALUE_MAX - 1;
    if (len > 0) std::memcpy(value, mask, len);
    value[len] = '\0';
    return static_cast<int>(len);
}

int proxy_system_property_get(const char* name, char* value) {
    const int index = find_sensitive_index(name);
    if (index >= 0) {
        const char* mask = kSensitiveProps[index].mask;
        log_prop_hit_once(index, name, mask);
        return write_masked_value(mask, value);
    }
    if (g_orig_prop_get != nullptr) return g_orig_prop_get(name, value);
    return 0;
}

struct ReadCallbackContext {
    PropReadCallbackFn callback;
    void* cookie;
};

void masked_read_callback_trampoline(void* cookie, const char* name,
                                      const char* value, std::uint32_t serial) {
    auto* context = static_cast<ReadCallbackContext*>(cookie);
    if (context == nullptr || context->callback == nullptr) return;

    const int index = find_sensitive_index(name);
    const char* out_value = value;
    if (index >= 0) {
        out_value = kSensitiveProps[index].mask;
        log_prop_hit_once(index, name, out_value);
    }
    context->callback(context->cookie, name, out_value != nullptr ? out_value : "", serial);
}

void proxy_system_property_read_callback(const prop_info* pi,
                                         PropReadCallbackFn callback,
                                         void* cookie) {
    if (g_orig_prop_read_callback == nullptr) return;
    if (callback == nullptr) {
        g_orig_prop_read_callback(pi, callback, cookie);
        return;
    }
    ReadCallbackContext context{callback, cookie};
    g_orig_prop_read_callback(pi, masked_read_callback_trampoline, &context);
}

// ── root / 文件探测隐藏 ────────────────────────────────────────────────────

struct BlockedPath {
    const char* path;
    bool prefix;
};

constexpr BlockedPath kBlockedPaths[] = {
    {"/system/bin/su", false},
    {"/system/bin/failsafe/su", false},
    {"/system/bin/magisk", false},
    {"/system/xbin/su", false},
    {"/system/xbin/daemonsu", false},
    {"/system_ext/bin/su", false},
    {"/system_ext/bin/magisk", false},
    {"/sbin/su", false},
    {"/sbin/.magisk", true},
    {"/su/bin/su", false},
    {"/su", false},
    {"/magisk", true},
    {"/dev/.magisk.unblock", false},
    {"/cache/.disable_magisk", false},
    {"/debug_ramdisk", true},
    {"/data/adb", true},
    {"/data/local/su", false},
    {"/data/local/bin/su", false},
    {"/data/local/xbin/su", false},
};

using AccessFn = int (*)(const char*, int);
using FAccessAtFn = int (*)(int, const char*, int, int);
using StatFn = int (*)(const char*, struct stat*);
using OpenFn = int (*)(const char*, int, ...);
using OpenAtFn = int (*)(int, const char*, int, ...);
using FopenFn = FILE* (*)(const char*, const char*);
using ReadlinkFn = ssize_t (*)(const char*, char*, size_t);
using ReadlinkAtFn = ssize_t (*)(int, const char*, char*, size_t);

AccessFn g_orig_access = nullptr;
FAccessAtFn g_orig_faccessat = nullptr;
StatFn g_orig_stat = nullptr;
StatFn g_orig_lstat = nullptr;
OpenFn g_orig_open = nullptr;
OpenFn g_orig_open64 = nullptr;
OpenAtFn g_orig_openat = nullptr;
FopenFn g_orig_fopen = nullptr;
FopenFn g_orig_fopen64 = nullptr;
ReadlinkFn g_orig_readlink = nullptr;
ReadlinkAtFn g_orig_readlinkat = nullptr;
std::atomic<bool> g_block_logged{false};

bool is_blocked_path(const char* path) {
    if (path == nullptr) return false;
    for (const auto& blocked : kBlockedPaths) {
        if (blocked.prefix) {
            const std::size_t n = std::strlen(blocked.path);
            if (std::strncmp(path, blocked.path, n) == 0 &&
                (path[n] == '\0' || path[n] == '/')) {
                return true;
            }
        } else if (std::strcmp(path, blocked.path) == 0) {
            return true;
        }
    }
    return false;
}

bool deny_if_blocked(const char* path) {
    if (!is_blocked_path(path)) return false;
    if (!g_block_logged.exchange(true)) LOGI("blocked native path probe: %s", path);
    errno = ENOENT;
    return true;
}

int proxy_access(const char* pathname, int mode) {
    if (deny_if_blocked(pathname)) return -1;
    return g_orig_access != nullptr ? g_orig_access(pathname, mode) : -1;
}

int proxy_faccessat(int dirfd, const char* pathname, int mode, int flags) {
    if (deny_if_blocked(pathname)) return -1;
    return g_orig_faccessat != nullptr ? g_orig_faccessat(dirfd, pathname, mode, flags) : -1;
}

int proxy_stat(const char* pathname, struct stat* statbuf) {
    if (deny_if_blocked(pathname)) return -1;
    return g_orig_stat != nullptr ? g_orig_stat(pathname, statbuf) : -1;
}

int proxy_lstat(const char* pathname, struct stat* statbuf) {
    if (deny_if_blocked(pathname)) return -1;
    return g_orig_lstat != nullptr ? g_orig_lstat(pathname, statbuf) : -1;
}

bool open_requires_mode(int flags) {
    if ((flags & O_CREAT) != 0) return true;
#ifdef O_TMPFILE
    if ((flags & O_TMPFILE) == O_TMPFILE) return true;
#endif
    return false;
}

mode_t read_open_mode(int flags, va_list args) {
    if (!open_requires_mode(flags)) return 0;
    return static_cast<mode_t>(va_arg(args, unsigned int));
}

int proxy_open(const char* pathname, int flags, ...) {
    va_list args;
    va_start(args, flags);
    const mode_t mode = read_open_mode(flags, args);
    va_end(args);
    if (deny_if_blocked(pathname)) return -1;
    if (g_orig_open == nullptr) return -1;
    return open_requires_mode(flags) ? g_orig_open(pathname, flags, mode)
                                     : g_orig_open(pathname, flags);
}

int proxy_open64(const char* pathname, int flags, ...) {
    va_list args;
    va_start(args, flags);
    const mode_t mode = read_open_mode(flags, args);
    va_end(args);
    if (deny_if_blocked(pathname)) return -1;
    if (g_orig_open64 == nullptr) return -1;
    return open_requires_mode(flags) ? g_orig_open64(pathname, flags, mode)
                                     : g_orig_open64(pathname, flags);
}

int proxy_openat(int dirfd, const char* pathname, int flags, ...) {
    va_list args;
    va_start(args, flags);
    const mode_t mode = read_open_mode(flags, args);
    va_end(args);
    if (deny_if_blocked(pathname)) return -1;
    if (g_orig_openat == nullptr) return -1;
    return open_requires_mode(flags) ? g_orig_openat(dirfd, pathname, flags, mode)
                                     : g_orig_openat(dirfd, pathname, flags);
}

FILE* proxy_fopen(const char* pathname, const char* mode) {
    if (deny_if_blocked(pathname)) return nullptr;
    return g_orig_fopen != nullptr ? g_orig_fopen(pathname, mode) : nullptr;
}

FILE* proxy_fopen64(const char* pathname, const char* mode) {
    if (deny_if_blocked(pathname)) return nullptr;
    return g_orig_fopen64 != nullptr ? g_orig_fopen64(pathname, mode) : nullptr;
}

ssize_t proxy_readlink(const char* pathname, char* buf, size_t bufsiz) {
    if (deny_if_blocked(pathname)) return -1;
    return g_orig_readlink != nullptr ? g_orig_readlink(pathname, buf, bufsiz) : -1;
}

ssize_t proxy_readlinkat(int dirfd, const char* pathname, char* buf, size_t bufsiz) {
    if (deny_if_blocked(pathname)) return -1;
    return g_orig_readlinkat != nullptr ? g_orig_readlinkat(dirfd, pathname, buf, bufsiz) : -1;
}

// ── ShadowHook 安装 ───────────────────────────────────────────────────────

bool hook_libc_symbol(const char* symbol, void* replacement, void** original) {
    if (g_shadowhook.hook_sym_name == nullptr) return false;
    void* stub = g_shadowhook.hook_sym_name("libc.so", symbol, replacement, original);
    if (stub != nullptr && *original != nullptr) {
        LOGI("hooked libc.so!%s", symbol);
        return true;
    }
    const int error = g_shadowhook.get_errno != nullptr ? g_shadowhook.get_errno() : -1;
    const char* message =
        g_shadowhook.to_errmsg != nullptr ? g_shadowhook.to_errmsg(error) : "unavailable";
    LOGW("hook libc.so!%s failed: errno=%d (%s)", symbol, error, message);
    return false;
}

int install_property_hooks() {
    int installed = 0;
    if (hook_libc_symbol("__system_property_get",
                         reinterpret_cast<void*>(proxy_system_property_get),
                         reinterpret_cast<void**>(&g_orig_prop_get))) {
        ++installed;
    }
    if (hook_libc_symbol("__system_property_read_callback",
                         reinterpret_cast<void*>(proxy_system_property_read_callback),
                         reinterpret_cast<void**>(&g_orig_prop_read_callback))) {
        ++installed;
    }
    return installed;
}

int install_file_hooks() {
    int installed = 0;
    installed += hook_libc_symbol("access", reinterpret_cast<void*>(proxy_access),
                                  reinterpret_cast<void**>(&g_orig_access)) ? 1 : 0;
    installed += hook_libc_symbol("faccessat", reinterpret_cast<void*>(proxy_faccessat),
                                  reinterpret_cast<void**>(&g_orig_faccessat)) ? 1 : 0;
    installed += hook_libc_symbol("stat", reinterpret_cast<void*>(proxy_stat),
                                  reinterpret_cast<void**>(&g_orig_stat)) ? 1 : 0;
    installed += hook_libc_symbol("lstat", reinterpret_cast<void*>(proxy_lstat),
                                  reinterpret_cast<void**>(&g_orig_lstat)) ? 1 : 0;
    installed += hook_libc_symbol("open", reinterpret_cast<void*>(proxy_open),
                                  reinterpret_cast<void**>(&g_orig_open)) ? 1 : 0;
    installed += hook_libc_symbol("open64", reinterpret_cast<void*>(proxy_open64),
                                  reinterpret_cast<void**>(&g_orig_open64)) ? 1 : 0;
    installed += hook_libc_symbol("openat", reinterpret_cast<void*>(proxy_openat),
                                  reinterpret_cast<void**>(&g_orig_openat)) ? 1 : 0;
    installed += hook_libc_symbol("fopen", reinterpret_cast<void*>(proxy_fopen),
                                  reinterpret_cast<void**>(&g_orig_fopen)) ? 1 : 0;
    installed += hook_libc_symbol("fopen64", reinterpret_cast<void*>(proxy_fopen64),
                                  reinterpret_cast<void**>(&g_orig_fopen64)) ? 1 : 0;
    installed += hook_libc_symbol("readlink", reinterpret_cast<void*>(proxy_readlink),
                                  reinterpret_cast<void**>(&g_orig_readlink)) ? 1 : 0;
    installed += hook_libc_symbol("readlinkat", reinterpret_cast<void*>(proxy_readlinkat),
                                  reinterpret_cast<void**>(&g_orig_readlinkat)) ? 1 : 0;
    return installed;
}

void run_self_tests() {
    if (g_orig_prop_get != nullptr) {
        char adb_port[PROP_VALUE_MAX] = {0};
        const int adb_len = __system_property_get("persist.adb.tcp.port", adb_port);
        LOGI("selftest persist.adb.tcp.port='%s' len=%d", adb_port, adb_len);

        char usb_config[PROP_VALUE_MAX] = {0};
        const int usb_len = __system_property_get("sys.usb.config", usb_config);
        LOGI("selftest sys.usb.config='%s' len=%d", usb_config, usb_len);

        char adbd_state[PROP_VALUE_MAX] = {0};
        const int adbd_len = __system_property_get("init.svc.adbd", adbd_state);
        LOGI("selftest init.svc.adbd='%s' len=%d", adbd_state, adbd_len);
    }
    if (g_orig_access != nullptr) {
        errno = 0;
        const int result = access("/system_ext/bin/su", F_OK);
        LOGI("selftest access(/system_ext/bin/su) rc=%d errno=%d", result, errno);
    }
}

void install_hooks() {
    if (!load_shadowhook()) {
        LOGW("shadowhook unavailable; native hooks skipped (fail-open)");
        return;
    }
    const int init_result = g_shadowhook.init(kShadowhookModeUnique, false);
    LOGI("shadowhook v%s init result=%d (%s)", g_shadowhook.get_version(),
         init_result, g_shadowhook.to_errmsg(init_result));

    const int property_hooks = install_property_hooks();
    const int file_hooks = install_file_hooks();
    LOGI("native hooks installed: property=%d file=%d", property_hooks, file_hooks);
    run_self_tests();
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {
    (void)vm;
    (void)reserved;
    bool expected = false;
    if (g_installed.compare_exchange_strong(expected, true)) {
        install_hooks();
    }
    return JNI_VERSION_1_6;
}
