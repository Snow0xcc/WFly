package io.github.libxposed.api;

import android.content.pm.ApplicationInfo;

import java.lang.reflect.Constructor;
import java.lang.reflect.Method;

/**
 * Compile-time stub for libxposed API 100 (LSPosed 1.9.x). The real XposedModule class is
 * provided by the framework at runtime; these method signatures must match it.
 */
@SuppressWarnings("unused")
public abstract class XposedModule implements XposedModuleInterface {
    public XposedModule(XposedInterface base, ModuleLoadedParam param) {
    }

    public String getFrameworkName() {
        return "";
    }

    public String getFrameworkVersion() {
        return "";
    }

    public long getFrameworkVersionCode() {
        return 0L;
    }

    public int getFrameworkPrivilege() {
        return 0;
    }

    public XposedInterface.MethodUnhooker<Method> hook(Method origin, int priority,
                                                       Class<? extends XposedInterface.Hooker> hooker) {
        return null;
    }

    public <T> XposedInterface.MethodUnhooker<Constructor<T>> hook(
            Constructor<T> origin, int priority,
            Class<? extends XposedInterface.Hooker> hooker) {
        return null;
    }

    public Object invokeOrigin(Method method, Object thisObject, Object... args)
            throws java.lang.reflect.InvocationTargetException,
            IllegalArgumentException, IllegalAccessException {
        return null;
    }

    public <T> T newInstanceOrigin(Constructor<T> constructor, Object... args)
            throws java.lang.reflect.InvocationTargetException,
            IllegalArgumentException, IllegalAccessException, InstantiationException {
        return null;
    }

    public void log(String message) {
    }

    public void log(String message, Throwable throwable) {
    }

    public ApplicationInfo getApplicationInfo() {
        return null;
    }
}
