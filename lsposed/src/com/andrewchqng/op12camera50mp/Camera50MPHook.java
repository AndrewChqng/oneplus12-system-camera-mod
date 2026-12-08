package com.andrewchqng.op12camera50mp;

import android.graphics.ImageFormat;
import android.graphics.Rect;
import android.graphics.YuvImage;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.Image;
import android.media.ImageReader;
import android.util.Log;
import android.util.Size;
import android.view.Surface;

import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * LSPosed hook that exposes native QCFA (50MP/48MP/64MP/32MP) sizes and
 * transparently bridges full-res JPEG ImageReaders through YUV_420_888 in opMode 0.
 */
public class Camera50MPHook implements IXposedHookLoadPackage {
    private static final String TAG = "OP12Cam50MP";
    private static final int BINNED_WIDTH_THRESHOLD = 4640;

    private static final Map<String, Size> QCFA_SIZES = new HashMap<>();
    private static final Map<Object, String> sCamIdByChars =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, String> sCamIdByMap =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> sQcfaActiveByDevice =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Boolean> sBridgedReaders =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, Image.Plane[]> sJpegPlanesByImage =
            Collections.synchronizedMap(new WeakHashMap<>());
    private static final Map<Object, ByteBuffer> sJpegBufByPlane =
            Collections.synchronizedMap(new WeakHashMap<>());

    private static final ThreadLocal<Boolean> sCreatingBridgedReader = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> sReadingRawYuv = new ThreadLocal<>();

    static {
        QCFA_SIZES.put("1", new Size(6560, 4928)); // 32MP Front
        QCFA_SIZES.put("2", new Size(8192, 6144)); // 50MP Main (LYT-808)
        QCFA_SIZES.put("3", new Size(8000, 6000)); // 48MP Ultrawide (IMX581)
        QCFA_SIZES.put("4", new Size(9248, 6944)); // 64MP Telephoto (OV64B40)
    }

    private static Constructor<?> sKeyCtor;

    private static void log(String msg) {
        Log.i(TAG, msg);
        XposedBridge.log(TAG + ": " + msg);
    }

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if ("android".equals(lpparam.packageName)) {
            return;
        }
        log("Loaded into package: " + lpparam.packageName);

        hookOplusPrivilegedCheck(lpparam.classLoader);
        hookCameraCharacteristics(lpparam.classLoader);
        hookStreamConfigMap(lpparam.classLoader);
        hookImageReaderBridge(lpparam.classLoader);
        hookCameraDeviceSession(lpparam.classLoader);
        hookConfigureStreamsChecked(lpparam.classLoader);
        hookSubmitCaptureRequest(lpparam.classLoader);
    }

    private void hookOplusPrivilegedCheck(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClassIfExists(
                    "android.hardware.camera2.OplusCameraManager", cl);
            if (cls == null) {
                Log.w(TAG, "OplusCameraManager not found");
                return;
            }
            XposedBridge.hookAllMethods(cls, "isPrivilegedApp", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    param.setResult(Boolean.TRUE);
                }
            });
            log("Hooked OplusCameraManager.isPrivilegedApp");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking OplusCameraManager", t);
        }
    }

    private void hookCameraCharacteristics(ClassLoader cl) {
        try {
            Class<?> cmCls = XposedHelpers.findClass(
                    "android.hardware.camera2.CameraManager", cl);
            XposedBridge.hookAllMethods(cmCls, "getCameraCharacteristics", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable() || param.args.length < 1 || !(param.args[0] instanceof String)) {
                        return;
                    }
                    String camId = (String) param.args[0];
                    Object res = param.getResult();
                    if (res instanceof CameraCharacteristics) {
                        sCamIdByChars.put(res, camId);
                    }
                }
            });

            XposedBridge.hookAllMethods(CameraCharacteristics.class, "get", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()) {
                        return;
                    }
                    Object res = param.getResult();
                    if (res instanceof StreamConfigurationMap) {
                        String camId = sCamIdByChars.get(param.thisObject);
                        if (camId != null) {
                            sCamIdByMap.put(res, camId);
                        }
                    }
                }
            });
            log("Hooked CameraManager.getCameraCharacteristics + CameraCharacteristics.get");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking getCameraCharacteristics", t);
        }
    }

    private void hookStreamConfigMap(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "android.hardware.camera2.params.StreamConfigurationMap", cl);
            XC_MethodHook sizeHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable() || param.args.length != 1
                            || !(param.args[0] instanceof Integer)) {
                        return;
                    }
                    int fmt = (Integer) param.args[0];
                    if (fmt != ImageFormat.JPEG) {
                        return;
                    }
                    String camId = sCamIdByMap.get(param.thisObject);
                    if (camId == null) {
                        return;
                    }
                    Size qcfaSize = QCFA_SIZES.get(camId);
                    if (qcfaSize == null) {
                        return;
                    }

                    Size[] orig = (Size[]) param.getResult();
                    if (orig == null) {
                        if ("getHighResolutionOutputSizes".equals(param.method.getName())) {
                            param.setResult(new Size[]{qcfaSize});
                            log("Injected high-res size " + qcfaSize
                                    + " for cam " + camId + " fmt=" + fmt);
                        }
                        return;
                    }
                    for (Size s : orig) {
                        if (s.getWidth() == qcfaSize.getWidth()
                                && s.getHeight() == qcfaSize.getHeight()) {
                            return;
                        }
                    }
                    Size[] updated = new Size[orig.length + 1];
                    updated[0] = qcfaSize;
                    System.arraycopy(orig, 0, updated, 1, orig.length);
                    param.setResult(updated);
                    log("Injected size " + qcfaSize + " via " + param.method.getName()
                            + " for cam " + camId + " fmt=" + fmt);
                }
            };
            XposedBridge.hookAllMethods(cls, "getOutputSizes", sizeHook);
            XposedBridge.hookAllMethods(cls, "getHighResolutionOutputSizes", sizeHook);
            log("Hooked StreamConfigurationMap output size methods");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking StreamConfigurationMap", t);
        }
    }

    private void hookImageReaderBridge(ClassLoader cl) {
        try {
            XposedBridge.hookAllMethods(ImageReader.class, "newInstance", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (param.args.length >= 4
                            && param.args[0] instanceof Integer
                            && param.args[1] instanceof Integer
                            && param.args[2] instanceof Integer) {
                        int w = (Integer) param.args[0];
                        int h = (Integer) param.args[1];
                        int fmt = (Integer) param.args[2];
                        if (w > BINNED_WIDTH_THRESHOLD && fmt == ImageFormat.JPEG) {
                            param.args[2] = ImageFormat.YUV_420_888;
                            sCreatingBridgedReader.set(Boolean.TRUE);
                            log("Bridged ImageReader " + w + "x" + h + " JPEG->YUV_420_888");
                        }
                    }
                }

                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    try {
                        if (Boolean.TRUE.equals(sCreatingBridgedReader.get())
                                && !param.hasThrowable()
                                && param.getResult() instanceof ImageReader) {
                            sBridgedReaders.put(param.getResult(), Boolean.TRUE);
                        }
                    } finally {
                        sCreatingBridgedReader.remove();
                    }
                }
            });

            XposedBridge.hookAllMethods(ImageReader.class, "getImageFormat", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(sBridgedReaders.get(param.thisObject))) {
                        param.setResult(ImageFormat.JPEG);
                    }
                }
            });

            XC_MethodHook acquireHook = new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (param.hasThrowable()
                            || !Boolean.TRUE.equals(sBridgedReaders.get(param.thisObject))
                            || !(param.getResult() instanceof Image)) {
                        return;
                    }
                    Image img = (Image) param.getResult();
                    if (sJpegPlanesByImage.containsKey(img)) {
                        return;
                    }
                    try {
                        int w = img.getWidth();
                        int h = img.getHeight();
                        byte[] nv21;
                        sReadingRawYuv.set(Boolean.TRUE);
                        try {
                            nv21 = yuv420ToNv21(img);
                        } finally {
                            sReadingRawYuv.remove();
                        }
                        ByteArrayOutputStream baos = new ByteArrayOutputStream(w * h / 2);
                        new YuvImage(nv21, ImageFormat.NV21, w, h, null)
                                .compressToJpeg(new Rect(0, 0, w, h), 95, baos);
                        byte[] jpeg = baos.toByteArray();
                        Image.Plane firstPlane;
                        sReadingRawYuv.set(Boolean.TRUE);
                        try {
                            firstPlane = img.getPlanes()[0];
                        } finally {
                            sReadingRawYuv.remove();
                        }
                        sJpegBufByPlane.put(firstPlane, ByteBuffer.wrap(jpeg));
                        sJpegPlanesByImage.put(img, new Image.Plane[]{firstPlane});
                        log("Converted bridged YUV frame " + w + "x" + h
                                + " -> JPEG (" + jpeg.length + " bytes)");
                    } catch (Throwable t) {
                        Log.e(TAG, "Failed converting bridged YUV frame", t);
                        XposedBridge.log(TAG + ": Failed converting bridged YUV frame: " + t);
                    }
                }
            };
            XposedBridge.hookAllMethods(ImageReader.class, "acquireLatestImage", acquireHook);
            XposedBridge.hookAllMethods(ImageReader.class, "acquireNextImage", acquireHook);

            Class<?> surfImgCls = XposedHelpers.findClassIfExists(
                    "android.media.ImageReader$SurfaceImage", cl);
            Class<?> imgTarget = surfImgCls != null ? surfImgCls : Image.class;

            XposedBridge.hookAllMethods(imgTarget, "getFormat", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (sJpegPlanesByImage.containsKey(param.thisObject)) {
                        param.setResult(ImageFormat.JPEG);
                    }
                }
            });

            XposedBridge.hookAllMethods(imgTarget, "getPlanes", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(sReadingRawYuv.get())) {
                        return;
                    }
                    Image.Plane[] planes = sJpegPlanesByImage.get(param.thisObject);
                    if (planes != null) {
                        param.setResult(planes);
                    }
                }
            });

            XposedBridge.hookAllMethods(imgTarget, "close", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    Image.Plane[] planes = sJpegPlanesByImage.remove(param.thisObject);
                    if (planes != null && planes.length > 0) {
                        sJpegBufByPlane.remove(planes[0]);
                    }
                }
            });

            Class<?> planeCls = XposedHelpers.findClassIfExists(
                    "android.media.ImageReader$SurfaceImage$SurfacePlane", cl);
            Class<?> planeTarget = planeCls != null ? planeCls : Image.Plane.class;

            XposedBridge.hookAllMethods(planeTarget, "getBuffer", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (Boolean.TRUE.equals(sReadingRawYuv.get())) {
                        return;
                    }
                    ByteBuffer buf = sJpegBufByPlane.get(param.thisObject);
                    if (buf != null) {
                        buf.rewind();
                        param.setResult(buf);
                    }
                }
            });
            XposedBridge.hookAllMethods(planeTarget, "getRowStride", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!Boolean.TRUE.equals(sReadingRawYuv.get())
                            && sJpegBufByPlane.containsKey(param.thisObject)) {
                        param.setResult(0);
                    }
                }
            });
            XposedBridge.hookAllMethods(planeTarget, "getPixelStride", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!Boolean.TRUE.equals(sReadingRawYuv.get())
                            && sJpegBufByPlane.containsKey(param.thisObject)) {
                        param.setResult(0);
                    }
                }
            });

            log("Hooked ImageReader YUV->JPEG bridge (" + imgTarget.getSimpleName()
                    + " / " + planeTarget.getSimpleName() + ")");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking ImageReader bridge", t);
        }
    }

    private void hookCameraDeviceSession(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "android.hardware.camera2.impl.CameraDeviceImpl", cl);
            XposedBridge.hookAllMethods(cls, "createCaptureSessionInternal", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!(param.method instanceof Method)) {
                        return;
                    }
                    Class<?>[] pTypes = ((Method) param.method).getParameterTypes();
                    int listIdx = -1;
                    int opModeIdx = -1;

                    for (int i = 0; i < pTypes.length; i++) {
                        if (List.class.isAssignableFrom(pTypes[i]) && listIdx == -1) {
                            listIdx = i;
                        } else if (pTypes[i] == int.class) {
                            opModeIdx = i;
                        }
                    }
                    if (listIdx == -1 || opModeIdx == -1) {
                        return;
                    }

                    @SuppressWarnings("unchecked")
                    List<OutputConfiguration> outputs =
                            (List<OutputConfiguration>) param.args[listIdx];
                    if (outputs == null) {
                        return;
                    }

                    StringBuilder sb = new StringBuilder();
                    boolean needsQcfa = false;
                    for (OutputConfiguration oc : outputs) {
                        if (oc == null) continue;
                        Size sz = getOutputSize(oc, cl);
                        int fmt = getOutputFormat(oc, cl);
                        if (sb.length() > 0) sb.append(", ");
                        sb.append(sz != null ? sz.toString() : "null").append(" fmt=").append(fmt);
                        if (sz != null && sz.getWidth() > BINNED_WIDTH_THRESHOLD) {
                            needsQcfa = true;
                        }
                    }

                    sQcfaActiveByDevice.put(param.thisObject, needsQcfa);
                    if (needsQcfa) {
                        log("QCFA session (opMode=" + param.args[opModeIdx]
                                + ") streams=[" + sb + "]");
                    }
                }
            });
            log("Hooked CameraDeviceImpl.createCaptureSessionInternal");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking createCaptureSessionInternal", t);
        }
    }

    private void hookConfigureStreamsChecked(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "android.hardware.camera2.impl.CameraDeviceImpl", cl);
            XposedBridge.hookAllMethods(cls, "configureStreamsChecked", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    if (!Boolean.TRUE.equals(sQcfaActiveByDevice.get(param.thisObject))) {
                        return;
                    }
                    log("configureStreamsChecked ret=" + param.getResult()
                            + " err=" + param.getThrowable());
                }
            });
            log("Hooked CameraDeviceImpl.configureStreamsChecked");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking configureStreamsChecked", t);
        }
    }

    private void hookSubmitCaptureRequest(ClassLoader cl) {
        try {
            Class<?> cls = XposedHelpers.findClass(
                    "android.hardware.camera2.impl.CameraDeviceImpl", cl);
            XposedBridge.hookAllMethods(cls, "submitCaptureRequest", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    if (!Boolean.TRUE.equals(sQcfaActiveByDevice.get(param.thisObject))) {
                        return;
                    }
                    for (Object arg : param.args) {
                        if (arg instanceof List<?>) {
                            for (Object item : (List<?>) arg) {
                                if (item instanceof CaptureRequest) {
                                    injectRequestTags((CaptureRequest) item);
                                }
                            }
                        } else if (arg instanceof CaptureRequest) {
                            injectRequestTags((CaptureRequest) arg);
                        }
                    }
                }
            });
            log("Hooked CameraDeviceImpl.submitCaptureRequest");
        } catch (Throwable t) {
            Log.e(TAG, "Failed hooking submitCaptureRequest", t);
        }
    }

    private static byte[] yuv420ToNv21(Image img) {
        int w = img.getWidth();
        int h = img.getHeight();
        Image.Plane[] planes = img.getPlanes();
        byte[] nv21 = new byte[w * h * 3 / 2];

        ByteBuffer yBuf = planes[0].getBuffer();
        int yRowStride = planes[0].getRowStride();
        int yPixelStride = planes[0].getPixelStride();
        int pos = 0;
        for (int r = 0; r < h; r++) {
            int rowStart = r * yRowStride;
            if (yPixelStride == 1) {
                yBuf.position(rowStart);
                yBuf.get(nv21, pos, w);
                pos += w;
            } else {
                for (int c = 0; c < w; c++) {
                    nv21[pos++] = yBuf.get(rowStart + c * yPixelStride);
                }
            }
        }

        ByteBuffer uBuf = planes[1].getBuffer();
        ByteBuffer vBuf = planes[2].getBuffer();
        int uvRowStride = planes[1].getRowStride();
        int uvPixelStride = planes[1].getPixelStride();
        int vRowStride = planes[2].getRowStride();
        int vPixelStride = planes[2].getPixelStride();
        int chromaH = h / 2;
        int chromaW = w / 2;
        for (int r = 0; r < chromaH; r++) {
            int uRow = r * uvRowStride;
            int vRow = r * vRowStride;
            for (int c = 0; c < chromaW; c++) {
                nv21[pos++] = vBuf.get(vRow + c * vPixelStride);
                nv21[pos++] = uBuf.get(uRow + c * uvPixelStride);
            }
        }
        return nv21;
    }

    private static Size getOutputSize(OutputConfiguration oc, ClassLoader cl) {
        try {
            Object sz = XposedHelpers.callMethod(oc, "getConfiguredSize");
            if (sz instanceof Size) return (Size) sz;
        } catch (Throwable ignored) {
        }
        try {
            Surface s = oc.getSurface();
            if (s != null) {
                Class<?> su = XposedHelpers.findClass(
                        "android.hardware.camera2.utils.SurfaceUtils", cl);
                return (Size) XposedHelpers.callStaticMethod(su, "getSurfaceSize", s);
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static int getOutputFormat(OutputConfiguration oc, ClassLoader cl) {
        try {
            Object fmt = XposedHelpers.callMethod(oc, "getConfiguredFormat");
            if (fmt instanceof Integer && (Integer) fmt != ImageFormat.UNKNOWN) {
                return (Integer) fmt;
            }
        } catch (Throwable ignored) {
        }
        try {
            Surface s = oc.getSurface();
            if (s != null) {
                Class<?> su = XposedHelpers.findClass(
                        "android.hardware.camera2.utils.SurfaceUtils", cl);
                return (Integer) XposedHelpers.callStaticMethod(su, "getSurfaceFormat", s);
            }
        } catch (Throwable ignored) {
        }
        return ImageFormat.UNKNOWN;
    }

    @SuppressWarnings("unchecked")
    private static <T> CaptureRequest.Key<T> makeKey(String name, Class<T> type) throws Exception {
        if (sKeyCtor == null) {
            sKeyCtor = CaptureRequest.Key.class.getDeclaredConstructor(String.class, Class.class);
            sKeyCtor.setAccessible(true);
        }
        return (CaptureRequest.Key<T>) sKeyCtor.newInstance(name, type);
    }

    private static void setVendorTag(Object metadataNative, String name, Class<?> type, Object val) {
        try {
            CaptureRequest.Key<?> key = makeKey(name, type);
            XposedHelpers.callMethod(metadataNative, "set", key, val);
        } catch (Throwable t) {
            Log.e(TAG, "Failed setting vendor tag " + name + "=" + val, t);
        }
    }

    private static void injectRequestTags(CaptureRequest req) {
        try {
            Object meta = XposedHelpers.getObjectField(req, "mLogicalCameraSettings");
            if (meta == null) return;
            setVendorTag(meta, "com.oplus.ultra.resolution.mode", Integer.class, 1);
        } catch (Throwable t) {
            Log.e(TAG, "Failed injectRequestTags", t);
        }
    }
}
