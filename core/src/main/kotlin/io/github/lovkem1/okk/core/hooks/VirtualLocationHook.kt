package io.github.lovkem1.okk.core.hooks

import android.content.Context
import android.os.Build
import android.os.Process
import android.util.Log
import io.github.lovkem1.okk.core.xposed.XC_MethodHook
import io.github.lovkem1.okk.core.xposed.XposedBridge
import io.github.lovkem1.okk.core.xposed.XposedHelpers
import org.luckypray.dexkit.DexKitBridge
import java.io.File
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.zip.ZipFile

/**
 * 虚拟定位（虚拟定位）。
 *
 * 原理：
 * 1. DexKit 用日志 tag 定位微信侧 `onLocationChanged`：
 *    - MicroMsg.SLocationListener
 *    - MicroMsg.SLocationListenerWgs84
 *    - MicroMsg.DefaultTencentLocationManager
 * 2. 在回调里拿到 Location 参数，Hook 其 `getLatitude` / `getLongitude` 返回设定值
 * 3. 额外 Hook `android.location.Location` 作为系统定位兜底
 *
 * 作用域：主进程（发送位置/附近的人等）。
 */
object VirtualLocationHook {
    private const val TAG = "OKK-VirtualLoc"

    private val installed = AtomicBoolean(false)
    private val dexKitAttempted = AtomicBoolean(false)
    private val dexKitNativeLoaded = AtomicBoolean(false)
    private val hookedClasses: MutableSet<Class<*>> =
        Collections.newSetFromMap(WeakHashMap())
    private val androidLocationHooked = AtomicBoolean(false)
    private val locationManagerHooked = AtomicBoolean(false)

    /** 已打印过日志的「类.方法」签名；每个签名只打一次，最多 [LOG_LIMIT] 条。 */
    private val loggedSigs = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private const val LOG_LIMIT = 30

    private fun shouldLog(sig: String): Boolean {
        if (loggedSigs.size >= LOG_LIMIT) return false
        return loggedSigs.add(sig)
    }

    /**
     * 判断当前调用栈是否来自模块自己的配置代码。
     * 配置代码要拿**真实**系统位置（自动填入当前坐标），不能被伪造值污染。
     */
    private fun calledFromOwnConfig(): Boolean {
        return Thread.currentThread().stackTrace.any {
            it.className.endsWith("core.hooks.VirtualLocationConfig")
        }
    }

    fun install(context: Context, classLoader: ClassLoader, modulePath: String? = null) {
        if (!installed.compareAndSet(false, true)) return
        // 任何 Hook 异常都必须安全跳过，不得阻塞微信启动
        runCatching { VirtualLocationConfig.clearLegacyState() }
            .onFailure { xlog("clear legacy state fail: ${it.message}") }
        // 暂不适配：设置页置灰的同时不安装 hook，避免提示成功但位置没变
        if (io.github.lovkem1.okk.core.compat.FeatureSuspend.contains(VirtualLocationConfig.KEY_ENABLED)) {
            xlog("install skipped: suspended (${io.github.lovkem1.okk.core.compat.FeatureSuspend.HINT})")
            return
        }
        xlog("install enabled=${VirtualLocationConfig.isEnabled()}")
        listOf(
            "androidLocation" to { hookAndroidLocation() },
            "locationManager" to { hookLocationManager() },
            "dexKit" to { installDexKitHooks(context, classLoader, modulePath) }
        ).forEach { (label, block) ->
            runCatching { block() }.onFailure {
                xlog("install $label skipped after error: ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    /**
     * 系统定位入口兜底：App 直接问 LocationManager 要位置时（微信部分路径会走这里），
     * 直接把返回对象里的经纬度字段改成虚拟值——字段写入比 getter Hook 更难被绕过。
     */
    private fun hookLocationManager() {
        if (!locationManagerHooked.compareAndSet(false, true)) return
        var hooked = 0
        val targets: List<Pair<String, Array<Class<*>>>> = listOf(
            "getLastKnownLocation" to arrayOf(String::class.java),
            "getLastLocation" to emptyArray()
        )
        for ((name, signature) in targets) {
            val method = runCatching {
                XposedHelpers.findMethodExact(
                    android.location.LocationManager::class.java,
                    name,
                    *signature
                )
            }.getOrNull() ?: continue
            runCatching {
                XposedBridge.hookMethod(method, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val loc = param.result as? android.location.Location ?: return
                        applyToLocation(loc, name)
                    }
                })
                hooked++
            }
        }
        xlog("LocationManager hooks: $hooked")
    }

    private fun installDexKitHooks(context: Context, classLoader: ClassLoader, modulePath: String?) {
        if (!dexKitAttempted.compareAndSet(false, true)) return
        runCatching {
            loadDexKitNative(context, modulePath)
            io.github.lovkem1.okk.core.compat.DexKitSupport.withBridge(classLoader) { bridge ->
                val tags = listOf(
                    "MicroMsg.SLocationListener",
                    "MicroMsg.SLocationListenerWgs84",
                    "MicroMsg.DefaultTencentLocationManager"
                )
                var count = 0
                for (tag in tags) {
                    count += hookOnLocationChangedByTag(bridge, classLoader, tag)
                }
                // WA DefaultManager：双字符串特征
                count += hookOnLocationChangedByStrings(
                    bridge,
                    classLoader,
                    "DefaultTencentLocationManager",
                    "MicroMsg.DefaultTencentLocationManager",
                    "[mlocationListener]error:%d, reason:%s"
                )
                // 版本无关兜底：扫描全部 onLocationChanged(单参) 并只保留参数类型像 Location 的
                count += hookOnLocationChangedGeneric(bridge, classLoader)
                // 全量经纬度 getter 兜底：微信/腾讯定位 SDK 常常直接调 getLatitude()/getLongitude()
                // 而不经过我们抓到的那几个 onLocationChanged，这里把所有位置类的 getter 一并改写。
                count += hookAllCoordinateGetters(bridge, classLoader)
                xlog("DexKit onLocationChanged hooks: $count")
            }
        }.onFailure {
            xlog("DexKit setup failed: ${it.javaClass.simpleName}: ${it.message}")
        }
    }

    /**
     * 不依赖日志字符串的通用扫描：任何 `onLocationChanged(<Location 系>)` 都挂上。
     * 微信 8.0.79+ 定位回调分散在多套 SDK（sapp / map / 旧 sdk），靠 tag 匹配会漏。
     */
    private fun hookOnLocationChangedGeneric(
        bridge: DexKitBridge,
        classLoader: ClassLoader
    ): Int {
        val descriptors = runCatching {
            bridge.findMethod {
                matcher {
                    name = "onLocationChanged"
                    paramCount = 1
                }
            }.map { it.descriptor }
                // 形如 Lxxx;->onLocationChanged(Lyyy;)V，只保留参数类型名像位置的
                .filter { desc ->
                    val argsStart = desc.indexOf('(', desc.indexOf("->"))
                    val param = if (argsStart >= 0) desc.substring(argsStart + 1, desc.indexOf(')')) else ""
                    param.contains("Location") || param.contains("location") ||
                        param.contains("TencentLocation") || param.contains("sapp") ||
                        param.contains("txlocation") || param.contains("geolocation") ||
                        param.contains("com/tencent/mapsdk")
                }
        }.getOrDefault(emptyList())

        var n = 0
        for (desc in descriptors.distinct()) {
            val method = runCatching { descriptorToMethod(desc, classLoader) }.getOrNull()
                ?: continue
            if (hookOnLocationChangedMethod(method, "Scan")) n++
        }
        xlog("generic onLocationChanged scanned=${descriptors.size} hooked=$n")
        return n
    }

    /** 扫描全部 getLatitude/getLongitude 无参 getter（double/float），统一改写成虚拟坐标 */
    private fun hookAllCoordinateGetters(bridge: DexKitBridge, classLoader: ClassLoader): Int {
        val descriptors = runCatching {
            bridge.findMethod {
                matcher {
                    name = "getLatitude"
                    paramCount = 0
                }
            }.map { it.descriptor } + bridge.findMethod {
                matcher {
                    name = "getLongitude"
                    paramCount = 0
                }
            }.map { it.descriptor }
        }.getOrDefault(emptyList())
        var n = 0
        for (desc in descriptors.distinct()) {
            val method = runCatching { descriptorToMethod(desc, classLoader) }.getOrNull() ?: continue
            if (hookCoordinateGetter(method)) n++
        }
        xlog("coordinate getters scanned=${descriptors.size} hooked=$n")
        return n
    }

    private val hookedGetterKeys = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    private fun hookCoordinateGetter(method: Method): Boolean {
        if (method.parameterTypes.isNotEmpty()) return false
        val rt = method.returnType
        if (rt != Double::class.javaPrimitiveType && rt != Double::class.javaObjectType &&
            rt != Float::class.javaPrimitiveType && rt != Float::class.javaObjectType
        ) return false
        val key = "${method.declaringClass.name}#${method.name}"
        if (!hookedGetterKeys.add(key)) return false
        val isLat = method.name.contains("at", ignoreCase = true) &&
            !method.name.contains("ong", ignoreCase = true)
        return runCatching {
            method.isAccessible = true
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!VirtualLocationConfig.isEnabled()) return
                    if (calledFromOwnConfig()) return
                    val (enabled, lat, lon) = VirtualLocationConfig.load()
                    if (!enabled) return
                    val value = if (isLat) lat else lon
                    param.result = when (rt) {
                        Float::class.javaPrimitiveType, Float::class.javaObjectType -> value.toFloat()
                        else -> value
                    }
                }
            })
            true
        }.getOrDefault(false)
    }

    private fun hookOnLocationChangedByTag(
        bridge: DexKitBridge,
        classLoader: ClassLoader,
        tag: String
    ): Int {
        return hookOnLocationChangedByStrings(bridge, classLoader, tag, tag)
    }

    private fun hookOnLocationChangedByStrings(
        bridge: DexKitBridge,
        classLoader: ClassLoader,
        label: String,
        vararg strings: String
    ): Int {
        val descriptors = runCatching {
            bridge.findMethod {
                matcher {
                    name = "onLocationChanged"
                    usingEqStrings(*strings)
                }
            }.map { it.descriptor }
        }.getOrDefault(emptyList())

        var n = 0
        for (desc in descriptors.distinct()) {
            val method = runCatching { descriptorToMethod(desc, classLoader) }.getOrNull()
                ?: continue
            if (hookOnLocationChangedMethod(method, "DexKit:$label")) n++
        }
        if (descriptors.isEmpty()) {
            xlog("DexKit miss onLocationChanged label=$label")
        }
        return n
    }

    private fun hookOnLocationChangedMethod(method: Method, label: String): Boolean {
        return runCatching {
            method.isAccessible = true
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    if (!VirtualLocationConfig.isEnabled()) return
                    // 参数 0 一般为 Location / TencentLocation
                    val location = param.args.firstOrNull() ?: return
                    // 先改字段（系统 Location 的 mLatitude、SDK 的 latitude/lat），
                    // 再 Hook getter（走方法读取的路径），两条路都堵死
                    applyToLocation(location, label)
                    hookLocationGetters(location.javaClass)
                }
            })
            xlog("hooked onLocationChanged via $label -> ${method.declaringClass.name}.${method.name}")
            true
        }.getOrDefault(false)
    }

    /** 系统 Location 兜底 */
    private fun hookAndroidLocation() {
        if (!androidLocationHooked.compareAndSet(false, true)) return
        runCatching {
            val clazz = android.location.Location::class.java
            hookLocationGetters(clazz)
            xlog("hooked android.location.Location getters")
        }.onFailure {
            xlog("android.location.Location hook failed: ${it.message}")
        }
    }

    /**
     * 对 Location 类的 getLatitude / getLongitude 改写返回值。
     * 同一 Class 只 hook 一次。
     */
    private fun hookLocationGetters(locationClass: Class<*>) {
        synchronized(hookedClasses) {
            if (hookedClasses.contains(locationClass)) return
            hookedClasses.add(locationClass)
        }
        var hooked = 0
        for (name in listOf("getLatitude", "getLongitude")) {
            locationClass.declaredMethods
                .filter {
                    it.name == name &&
                        it.parameterTypes.isEmpty() &&
                        (it.returnType == Double::class.javaPrimitiveType ||
                            it.returnType == Double::class.javaObjectType ||
                            it.returnType == Float::class.javaPrimitiveType ||
                            it.returnType == Float::class.javaObjectType)
                }
                .forEach { method ->
                    runCatching {
                        method.isAccessible = true
                        val isLat = name == "getLatitude"
                        XposedBridge.hookMethod(method, object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!VirtualLocationConfig.isEnabled()) return
                                val (enabled, lat, lon) = VirtualLocationConfig.load()
                                if (!enabled) return
                                val value = if (isLat) lat else lon
                                param.result = when (method.returnType) {
                                    Float::class.javaPrimitiveType,
                                    Float::class.javaObjectType -> value.toFloat()
                                    else -> value
                                }
                                // 每个 类.方法 只打一次，便于判断「哪条读取路径真的被改写」
                                if (shouldLog("${method.declaringClass.name}.${method.name}")) {
                                    val origin = runCatching {
                                        XposedBridge.invokeOriginalMethod(
                                            method,
                                            param.thisObject,
                                            emptyArray()
                                        )
                                    }.getOrNull()
                                    xlog(
                                        "apply ${method.declaringClass.name}.${method.name} " +
                                            "origin=$origin -> $value"
                                    )
                                }
                            }
                        })
                        hooked++
                    }
                }
        }
        // 再扫父类（部分实现把 getter 放在父接口实现类）
        locationClass.superclass?.let { superClz ->
            if (superClz != Any::class.java && superClz.name != "java.lang.Object") {
                hookLocationGetters(superClz)
            }
        }
        if (hooked > 0) {
            xlog("hooked $hooked getters on ${locationClass.name}")
        }
    }

    /**
     * 直接改位置对象里的数值字段。
     *
     * 为什么需要：腾讯定位 SDK 的 `TencentLocation` 实现类（如 `c.t.m.sapp.g.ez`）
     * 往往把经纬度放在 **public 字段** 里，微信读的是字段而不是 getter，
     * 只 Hook `getLatitude()` 会完全失效。
     */
    private fun applyToLocation(loc: Any, source: String) {
        if (!VirtualLocationConfig.isEnabled()) return
        val (enabled, lat, lon) = VirtualLocationConfig.load()
        if (!enabled) return
        // 模块自身「读取真实位置」的调用不能被改写（选点初始中心点 / 自动填入当前位置）
        if (calledFromOwnConfig()) return

        var cursor: Class<*>? = loc.javaClass
        var patched = false
        while (cursor != null && cursor != Any::class.java) {
            for (f in cursor.declaredFields) {
                val n = f.name
                val target = when (n) {
                    "mLatitude", "latitude", "lat" -> lat
                    "mLongitude", "longitude", "lng", "lon" -> lon
                    else -> continue
                }
                if (java.lang.reflect.Modifier.isStatic(f.modifiers)) continue
                val ok = runCatching {
                    f.isAccessible = true
                    when (f.type) {
                        java.lang.Double.TYPE, java.lang.Double::class.java -> f.setDouble(loc, target)
                        java.lang.Float.TYPE, java.lang.Float::class.java -> f.setFloat(loc, target.toFloat())
                        else -> return@runCatching false
                    }
                    true
                }.getOrDefault(false)
                if (ok) patched = true
            }
            cursor = cursor.superclass
        }
        if (patched && shouldLog("field:${loc.javaClass.name}:$source")) {
            xlog("patched fields ${loc.javaClass.name} via $source -> $lat, $lon")
        }
    }

    // ── DexKit native / descriptor（与 AntiRevoke 同套路）──────────────────

    private fun loadDexKitNative(context: Context, modulePath: String?) {
        if (dexKitNativeLoaded.get()) return
        runCatching {
            System.loadLibrary("dexkit")
        }.onSuccess {
            dexKitNativeLoaded.set(true)
            return
        }
        val apkPath = modulePath ?: return
        val abi = if (Process.is64Bit()) {
            Build.SUPPORTED_64_BIT_ABIS.firstOrNull() ?: "arm64-v8a"
        } else {
            Build.SUPPORTED_32_BIT_ABIS.firstOrNull() ?: "armeabi-v7a"
        }
        val out = File(context.cacheDir, "abc_${abi}_libdexkit.so")
        ZipFile(apkPath).use { zip ->
            val entry = zip.getEntry("lib/$abi/libdexkit.so") ?: return
            zip.getInputStream(entry).use { input ->
                out.outputStream().use { output -> input.copyTo(output) }
            }
        }
        System.load(out.absolutePath)
        dexKitNativeLoaded.set(true)
    }

    private fun descriptorToMethod(descriptor: String, classLoader: ClassLoader): Method {
        val arrow = descriptor.indexOf("->")
        val argsStart = descriptor.indexOf('(', arrow)
        require(arrow > 1 && argsStart > arrow) { descriptor }
        val className = descriptor.substring(1, arrow - 1).replace('/', '.')
        val methodName = descriptor.substring(arrow + 2, argsStart)
        val signature = descriptor.substring(argsStart)
        var clazz: Class<*>? = classLoader.loadClass(className)
        while (clazz != null) {
            clazz.declaredMethods.firstOrNull { method ->
                method.name == methodName && methodSignature(method) == signature
            }?.let {
                it.isAccessible = true
                return it
            }
            clazz = clazz.superclass
        }
        throw NoSuchMethodException(descriptor)
    }

    private fun methodSignature(method: Method): String {
        return buildString {
            append('(')
            method.parameterTypes.forEach { append(typeSignature(it)) }
            append(')')
            append(typeSignature(method.returnType))
        }
    }

    private fun typeSignature(type: Class<*>): String {
        if (type.isPrimitive) {
            return when (type) {
                java.lang.Integer.TYPE -> "I"
                java.lang.Void.TYPE -> "V"
                java.lang.Boolean.TYPE -> "Z"
                java.lang.Character.TYPE -> "C"
                java.lang.Byte.TYPE -> "B"
                java.lang.Short.TYPE -> "S"
                java.lang.Float.TYPE -> "F"
                java.lang.Long.TYPE -> "J"
                java.lang.Double.TYPE -> "D"
                else -> error("Unknown primitive $type")
            }
        }
        if (type.isArray) return type.name.replace('.', '/')
        return "L${type.name.replace('.', '/')};"
    }

    private fun xlog(msg: String) {
        Log.i(TAG, msg)
        try {
            XposedBridge.log("[$TAG] $msg")
        } catch (_: Throwable) {
        }
    }
}
