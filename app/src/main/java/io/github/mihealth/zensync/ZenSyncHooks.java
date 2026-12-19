package io.github.mihealth.zensync;

import android.content.Context;
import android.content.Intent;
import android.database.ContentObserver;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.concurrent.TimeUnit;

import io.github.libxposed.api.XposedInterface.ExceptionMode;
import io.github.libxposed.api.XposedModule;

/**
 * Path-B fallback for watches without capability bit 4 (zen rule sync).
 *
 * <p>On a HyperOS ROM that supports path B, Mi Health only registers the
 * {@code miui.intent.action.ZEN_RULE_CHANGED} receiver, path A
 * ({@code ZenUtils}, gated on SDK &lt; 35) is disabled, and path B itself requires
 * capability bit 4 on the watch. A watch that only speaks 2/23 therefore gets no entry,
 * no {@code syncZenModeMode} on connect and drops every incoming 2/23.
 *
 * <p>When the ROM supports path B and the watch declares {@code quiet_mode} but not bit 4:
 * <ul>
 *   <li>{@code ZenUtils.isSupportZenMode} reports true: shows the entry and guide switch,
 *       enables {@code syncZenModeMode} on connect, the open-switch push, and 2/42 handling,
 *       all of which end in {@code postSyncZenMode} (2/23).</li>
 *   <li>Phone to watch: the path-B broadcast runs path A's observer logic, which compares
 *       {@code preValue} and calls {@code postSyncZenMode}.</li>
 *   <li>Watch to phone: {@code postSetZenMode} goes through
 *       {@code ExtraNotificationManager.updateZenRules} instead of
 *       {@code setInterruptionFilter}. The system does not echo a broadcast for that call,
 *       so the change is not pushed back to the watch.</li>
 * </ul>
 */
final class ZenSyncHooks {
    private static final String ACTION_ZEN_RULE_CHANGED = "miui.intent.action.ZEN_RULE_CHANGED";
    private static final String FEATURE_QUIET_MODE = "quiet_mode";
    private static final long CAPABILITY_ZEN_RULE_SYNC = 4L;

    private static final String ZEN_UTILS = "com.xiaomi.fitness.devicesettings.utils.ZenUtils";
    private static final String ZEN_MODE_SYNC_HELPER = "com.xiaomi.fitness.devicesettings.common.zenmode.ZenModeSyncHelper";
    private static final String ZEN_MODE_SYNC_RECEIVER = ZEN_MODE_SYNC_HELPER + "$mZenModeSyncReceiver$1";
    private static final String WEARABLE_DEVICE_MODEL = "com.xiaomi.fitness.device.manager.export.WearableDeviceModel";
    private static final String WEARABLE_DEVICE_MANAGER = "com.xiaomi.fitness.device.manager.export.WearableDeviceManager";
    private static final String DEVICE_MODEL = "com.xiaomi.fitness.device.manager.DeviceModel";

    private final XposedModule module;

    private final Method isSupportZenMode;
    private final Method postSetZenMode;
    private final Method onZenRuleChanged;
    private final Field zenContentObserver;
    private final Field zenPreValue;

    private final Method getApplication;
    private final Field zenModeSyncHelperInstance;
    private final Method isSupportZenSyncRom;
    private final Field wearableManagerCompanion;
    private final Method getWearableManager;
    private final Method getCurrentDeviceModel;
    private final Method isDeviceConnected;
    private final Method getDeviceCapabilityV3;
    private final Method getDid;
    private final Method isSupportFeature;
    private final Method updateZenRules;

    /** ROM support for path B never changes at runtime; resolved on first use. */
    private volatile Boolean romSupportsPathB;

    ZenSyncHooks(XposedModule module, ClassLoader cl) throws ReflectiveOperationException {
        this.module = module;

        // Load without initializing: ZenUtils' static init needs the Application.
        Class<?> zenUtils = load(cl, ZEN_UTILS);
        Class<?> syncHelper = load(cl, ZEN_MODE_SYNC_HELPER);
        Class<?> wearableModel = load(cl, WEARABLE_DEVICE_MODEL);
        Class<?> wearableManager = load(cl, WEARABLE_DEVICE_MANAGER);
        Class<?> companion = load(cl, WEARABLE_DEVICE_MANAGER + "$Companion");
        Class<?> deviceModel = load(cl, DEVICE_MODEL);

        isSupportZenMode = zenUtils.getDeclaredMethod("isSupportZenMode", wearableModel);
        postSetZenMode = zenUtils.getDeclaredMethod("postSetZenMode", boolean.class);
        onZenRuleChanged = load(cl, ZEN_MODE_SYNC_RECEIVER).getDeclaredMethod("onReceive", Context.class, Intent.class);
        zenContentObserver = accessible(zenUtils.getDeclaredField("contentObserver"));
        zenPreValue = accessible(zenUtils.getDeclaredField("preValue"));

        getApplication = load(cl, "com.xiaomi.fitness.common.extensions.ApplicationExtKt").getDeclaredMethod("getApplication");
        zenModeSyncHelperInstance = syncHelper.getDeclaredField("INSTANCE");
        isSupportZenSyncRom = syncHelper.getDeclaredMethod("isSupportZenSyncRom", Context.class);
        // Kotlin companion field; jadx displays it renamed to INSTANCE.
        wearableManagerCompanion = wearableManager.getDeclaredField("Companion");
        getWearableManager = load(cl, "com.xiaomi.fitness.device.manager.export.DeviceManagerExtKt").getDeclaredMethod("getInstance", companion);
        getCurrentDeviceModel = wearableManager.getMethod("getCurrentDeviceModel");
        isDeviceConnected = wearableManager.getMethod("isConnected");
        getDeviceCapabilityV3 = wearableManager.getMethod("getDeviceCapabilityV3", String.class);
        getDid = deviceModel.getMethod("getDid");
        isSupportFeature = load(cl, "com.xiaomi.fitness.device.manager.DeviceModelExtKt").getDeclaredMethod("isSupportFeature", deviceModel, String.class);

        // Same private ROM API the app calls via reflection in ZenModeSyncHelper.updatePhoneZenRules.
        updateZenRules = accessible(Class.forName("android.app.ExtraNotificationManager")
                .getDeclaredMethod("updateZenRules", Context.class, boolean.class, long.class, java.util.List.class));
    }

    void install() {
        // Entry visibility, guide switch, syncZenModeMode on connect, open-switch push, 2/42.
        module.hook(isSupportZenMode)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    boolean supported = (Boolean) chain.proceed();
                    return supported || usePathBFallback(chain.getArg(0));
                });

        // Watch -> phone (2/23 via handleDeviceSetQuietMode).
        module.hook(postSetZenMode)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    if (!usePathBFallback(null)) {
                        return chain.proceed();
                    }
                    setPhoneManualZen((Boolean) chain.getArg(0));
                    return null;
                });

        // Phone -> watch: path-B broadcast drives path A's observer, i.e. postSyncZenMode.
        module.hook(onZenRuleChanged)
                .setExceptionMode(ExceptionMode.PROTECTIVE)
                .intercept(chain -> {
                    chain.proceed();
                    Intent intent = (Intent) chain.getArg(1);
                    if (intent != null && ACTION_ZEN_RULE_CHANGED.equals(intent.getAction())
                            && (Boolean) isDeviceConnected.invoke(wearableManager())
                            && usePathBFallback(null)) {
                        module.log(Log.INFO, ZenSyncModule.TAG, "ZEN_RULE_CHANGED -> postSyncZenMode check");
                        ((ContentObserver) zenContentObserver.get(null)).onChange(false);
                    }
                    return null;
                });
    }

    /**
     * True when the ROM supports path B but the given (or current) watch lacks bit 4 and
     * supports the 2/23 quiet mode command. Watches with bit 4 keep the app's own path B.
     */
    private boolean usePathBFallback(Object model) throws ReflectiveOperationException {
        if (!romSupportsPathB()) {
            return false;
        }
        Object manager = wearableManager();
        if (model == null) {
            model = getCurrentDeviceModel.invoke(manager);
            if (model == null) {
                return false;
            }
        }
        long capabilities = (Long) getDeviceCapabilityV3.invoke(manager, getDid.invoke(model));
        if ((capabilities & CAPABILITY_ZEN_RULE_SYNC) != 0) {
            return false;
        }
        return (Boolean) isSupportFeature.invoke(null, model, FEATURE_QUIET_MODE);
    }

    private boolean romSupportsPathB() throws ReflectiveOperationException {
        Boolean cached = romSupportsPathB;
        if (cached == null) {
            cached = (Boolean) isSupportZenSyncRom.invoke(zenModeSyncHelperInstance.get(null), application());
            romSupportsPathB = cached;
        }
        return cached;
    }

    /**
     * Mirrors postSetZenMode: record preValue first so the resulting state is not treated as
     * a phone-side change. updateZenRules only applies the manual state when the timestamp is
     * newer than the phone's last manual change (seconds, like manual_zen_mode_last_update_time).
     * The empty rule list matches removeDeviceZenRule: this watch never had rules written.
     */
    private void setPhoneManualZen(boolean open) {
        try {
            zenPreValue.setBoolean(null, open);
            long nowSeconds = TimeUnit.MILLISECONDS.toSeconds(System.currentTimeMillis());
            updateZenRules.invoke(null, application(), open, nowSeconds, new ArrayList<>());
            module.log(Log.INFO, ZenSyncModule.TAG, "watch -> phone zen " + open + " via updateZenRules @" + nowSeconds);
        } catch (ReflectiveOperationException e) {
            // Do not fall back to setInterruptionFilter: on SDK 35+ it creates an implicit app rule.
            module.log(Log.ERROR, ZenSyncModule.TAG, "updateZenRules failed", e);
        }
    }

    private Context application() throws ReflectiveOperationException {
        return (Context) getApplication.invoke(null);
    }

    private Object wearableManager() throws ReflectiveOperationException {
        return getWearableManager.invoke(null, wearableManagerCompanion.get(null));
    }

    private static Class<?> load(ClassLoader cl, String name) throws ClassNotFoundException {
        return Class.forName(name, false, cl);
    }

    private static <T extends java.lang.reflect.AccessibleObject> T accessible(T member) {
        member.setAccessible(true);
        return member;
    }
}
