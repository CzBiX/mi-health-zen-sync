package io.github.mihealth.zensync;

import android.util.Log;

import java.util.Set;

import io.github.libxposed.api.XposedModule;

public final class ZenSyncModule extends XposedModule {
    static final String TAG = "MiHealthZenSync";

    private static final Set<String> TARGET_PACKAGES = Set.of("com.mi.health", "com.xiaomi.wearable");

    @Override
    public void onPackageReady(PackageReadyParam param) {
        if (!param.isFirstPackage() || !TARGET_PACKAGES.contains(param.getPackageName())) {
            return;
        }
        try {
            new ZenSyncHooks(this, param.getClassLoader()).install();
            log(Log.INFO, TAG, "hooks installed in " + param.getPackageName());
        } catch (Throwable t) {
            log(Log.ERROR, TAG, "failed to install hooks", t);
        }
    }
}
