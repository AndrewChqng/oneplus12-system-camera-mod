package com.andrewchqng.op12defaultcam5;

import android.util.Log;

import java.util.ArrayList;
import java.util.List;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed hook that reorders CameraManager.getCameraIdList() so Logical Camera 5
 * (UW + Main + Tele) is listed first and becomes the default back camera.
 */
public class DefaultCam5Hook implements IXposedHookLoadPackage {
    private static final String TAG = "OP12DefaultCam5";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("android".equals(lpparam.packageName)) {
            return;
        }
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "android.hardware.camera2.CameraManager", lpparam.classLoader);
            XposedBridge.hookAllMethods(cls, "getCameraIdList", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()) {
                        return;
                    }
                    Object res = param.getResult();
                    if (!(res instanceof String[])) {
                        return;
                    }
                    String[] ids = (String[]) res;
                    int idx5 = -1;
                    for (int i = 0; i < ids.length; i++) {
                        if ("5".equals(ids[i])) {
                            idx5 = i;
                            break;
                        }
                    }
                    if (idx5 <= 0) {
                        return;
                    }
                    List<String> reordered = new ArrayList<>(ids.length);
                    reordered.add("5");
                    for (int i = 0; i < ids.length; i++) {
                        if (i != idx5) {
                            reordered.add(ids[i]);
                        }
                    }
                    param.setResult(reordered.toArray(new String[0]));
                }
            });
            XposedBridge.log(TAG + ": Hooked getCameraIdList in " + lpparam.packageName);
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking getCameraIdList", t);
        }
    }
}
