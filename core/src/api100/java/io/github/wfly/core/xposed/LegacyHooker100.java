package io.github.wfly.core.xposed;

import androidx.annotation.Keep;

import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.annotations.AfterInvocation;
import io.github.libxposed.api.annotations.BeforeInvocation;
import io.github.libxposed.api.annotations.XposedHooker;

/**
 * libxposed API 100 的框架 Hooker 类。
 *
 * 该类必须是 public 且带 @XposedHooker，before/after 必须是 public static 并带对应注解；
 * 真正的多回调派发逻辑位于 XposedBridge.before100 / after100。
 */
@Keep
@XposedHooker
public final class LegacyHooker100 implements XposedInterface.Hooker {
    private LegacyHooker100() {
    }

    @Keep
    public static final class HookContext {
        final XC_MethodHook callback;
        final XC_MethodHook.MethodHookParam param;

        HookContext(XC_MethodHook callback, XC_MethodHook.MethodHookParam param) {
            this.callback = callback;
            this.param = param;
        }
    }

    @Keep
    @BeforeInvocation
    public static HookContext before(XposedInterface.BeforeHookCallback callback) {
        return XposedBridge.before100(callback);
    }

    @Keep
    @AfterInvocation
    public static void after(XposedInterface.AfterHookCallback callback, HookContext context) {
        XposedBridge.after100(callback, context);
    }
}
