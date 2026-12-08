# 50MP / Full-Resolution Camera Research & Possible Solutions

This document summarizes reverse-engineering findings from the OnePlus 12 (`waffle` / `lanai`, Project `22825`, Android 14+ / Linux 6.1) camera stack regarding why third-party Camera2 apps are capped at 2×2 binned resolutions (`12.6 MP` / `12.0 MP` / `16.1 MP` / `8.1 MP`) and how 50MP / 48MP / 64MP / 32MP output can be unlocked.

---

## 1. Why Third-Party Apps Only See Binned Resolutions

1. **In-Sensor Remosaic Skips Standard `ULTRA_HIGH_RESOLUTION_SENSOR`:**
   - In `/vendor/lib64/hw/camera.qcom.so` (`0x40d5c8`), the HAL logs:
     `Skip adding SWRemosaic QCFA Capability regardless of override setting - Special Sensor`
   - Because the sensors (`LYT-808`, `IMX581`, `OV64B40`) use hardware/in-sensor remosaic (`com.oplus.QCFARemosaicType = 1`, tag `0x80eb0017`), Qualcomm's standard `ULTRA_HIGH_RESOLUTION_SENSOR` capability builder is bypassed.

2. **`FillMetadataByMaxOperation` Actively Strips `*MaximumResolution` Tags:**
   - In `/vendor/lib64/hw/com.qti.chi.override.so` (`0x32ee00`–`0x32f290`), `FillMetadataByMaxOperation` explicitly calls `delete_camera_metadata_entry` on:
     - `0xd0014` (`availableStreamConfigurationsMaximumResolution`)
     - `0xf000b–0xf000e` (`activeArraySizeMaximumResolution`, `pixelArraySizeMaximumResolution`, `preCorrectionActiveArraySizeMaximumResolution`, `binningFactor`)
     - `0x190009–0x19000e` (HEIC/Depth max-res keys)

3. **CamX Override Settings Are Stripped & `OpenUltraHighResForXts` Is Ignored:**
   - `libcamxsettingsmanager.so` does not contain `exposeFullSizeForQCFA` (only `enableSensorRemosaic` and `remosaicType`).
   - Testing `OpenUltraHighResForXts = true` in `/odm/etc/camera/CameraHWConfiguration.config` (evaluated in `com.qti.chi.override.so` at `0x327438`) produces no change on normal OxygenOS/ColorOS boots (it is gated for GSI/XTS mode).

---

## 2. How Stock `OplusCamera` Captures 50MP / 48MP / 64MP / 32MP

Inspection of `/odm/etc/camera/CameraOemConfiguration.config`, `/odm/etc/camera/CameraHWConfiguration.config`, `oplus-framework.jar`, and `OplusCamera.apk` (`HighPixelMode.java`) shows:

1. **Physical Camera IDs Only:**
   - `Mode[13] = 0x8001; 0x0002; 0x0010; 0` → Front (`1`, `6560×4928`)
   - `Mode[14] = 0x8001; 0x001C; 0x0010; 0` → Rear HiRes (`2` Main `8192×6144`, `3` UW `8000×6000`, `4` Tele `9248×6944`, bitmask `0x1C`)
2. **Custom Vendor Operating Mode (`0x8001` / `32769`):**
   - In AOSP `libcameraservice.so` (`SessionConfigurationUtils`), `operatingMode >= 0x8000` bypasses strict `availableStreamConfigurations` size validation for privileged clients.
   - `camera.qcom.so` (`0x1e8d9b8`) validates the full-size stream against `[OemSupportedQCFAImageSizes0/2/3]` (`8192×6144`, `8000×6000`, `9248×6944`).
3. **Required Vendor Tags:**
   - `com.oplus.is.sdk.camera.package` → triggers `OplusCameraManagerGlobal.setIsCameraUnitSession(true)` (Binder transaction `0x2720`).
   - `com.oplus.ultra.resolution.mode` (`0x80ec004f`) = `1` → selects `feature_mask = 0x0010` (QCFA sensor mode `index = 0`).
   - `com.oplus.isRawMax` (`0x80ec0009`) = `1` → used for full-size RAW capture.
4. **Native Privileged Check (`cameraserver` / `libcsextimpl.so`):**
   - `CameraServiceExtImpl::is3rdPartyAppPrivileged` checks `ro.camera.privileged.3rdpartyApp` (`;`-delimited) and `persist.vendor.camera.privapp.list` / `vendor.camera.aux.packagelist` (`,`-delimited).

---

## 3. Possible Solutions

### Solution A: Hybrid KernelSU + LSPosed Module (Recommended — No HAL Binary Patching)

Split the work between native properties (KernelSU) and Java Camera2 API hooks (LSPosed):

1. **KernelSU (`service.sh`):**
   Allowlist target third-party camera package names in native `cameraserver` properties using `resetprop`:
   ```sh
   /data/adb/ksu/bin/resetprop ro.camera.privileged.3rdpartyApp "com.mediatek.expert.mtkcamhelper;com.aiunit.aon;net.sourceforge.opencamera;com.motioncam;"
   /data/adb/ksu/bin/resetprop vendor.camera.aux.packagelist "org.codeaurora.snapcam,net.sourceforge.opencamera,com.motioncam"
   setprop persist.vendor.camera.privapp.list "org.codeaurora.snapcam,net.sourceforge.opencamera,com.motioncam"
   ```

2. **LSPosed Module (scoped to target camera apps):**
   - **Bypass Java privileged check:** Hook `android.hardware.camera2.OplusCameraManager#isPrivilegedApp(String)` → return `true`. (`CameraDeviceImpl.checkPrivilegedAppList()` delegates to this via `ICameraDeviceImplExt.extendPrivilegedAppList()`.)
   - **Advertise QCFA sizes:** Hook `CameraManager#getCameraCharacteristics(String)` to tag each `StreamConfigurationMap` with its `cameraId`, then hook `StreamConfigurationMap#getOutputSizes(int)` / `getHighResolutionOutputSizes(int)` to prepend `8192×6144` (`"2"`), `8000×6000` (`"3"`), `9248×6944` (`"4"`), or `6560×4928` (`"1"`) for `JPEG`, `YUV_420_888`, `RAW_SENSOR`, and `RAW10`.
   - **Upgrade session only when full-res is requested:** Hook `CameraDeviceImpl#createCaptureSessionInternal(...)` / `configureStreamsChecked(...)`. If any `OutputConfiguration` surface has `width > 4640`, switch `operatingMode` from `0` to `0x8001` (`32769`) and attach `com.oplus.is.sdk.camera.package = 1`, `com.oplus.ultra.resolution.mode = 1`, and (if RAW) `com.oplus.isRawMax = 1` to `sessionParams`. Leave normal binned/video sessions at `operatingMode = 0` so ZSL, EIS, and 60fps video continue working normally.
   - **CaptureRequest tags & coordinate scaling:** Hook `CameraDeviceImpl#submitCaptureRequest(...)` when in QCFA mode to inject `com.oplus.ultra.resolution.mode = 1` (and `com.oplus.isRawMax = 1` for RAW). Verify/scale `SCALER_CROP_REGION` and `CONTROL_AF_REGIONS` / `CONTROL_AE_REGIONS` by `2×` if the HAL expects full-array coordinates rather than binned active-array (`4096×3072`) coordinates.

---

### Solution B: HAL Binary Patch (`/vendor/lib64/hw/`) via KernelSU Bind-Mount

Directly patch `com.qti.chi.override.so` and `camera.qcom.so` and bind-mount them in `post-fs-data.sh`:
1. In `camera.qcom.so` (`0x40d584`–`0x40d5e8`), bypass the `"Special Sensor"` early return so standard `ULTRA_HIGH_RESOLUTION_SENSOR` metadata is populated.
2. In `com.qti.chi.override.so` (`0x32ee00`–`0x32f290`), skip the `delete_camera_metadata_entry` calls in `FillMetadataByMaxOperation` for `0xd0014` and `0xf000b–0xf000e`.

**Pros:** Works with any Android 12+ app supporting `MAXIMUM_RESOLUTION` without LSPosed.  
**Cons:** Tightly coupled to exact ROM/vendor `.so` build offsets; breaks on OTA updates unless re-patched; requires verifying `QCFARemosaicType` compatibility when standard `MAXIMUM_RESOLUTION` sessions are opened.

---

### Solution C: GCam / App-Level Workarounds (No Code Changes)

- **GCam (AGC / LMC / BSG) Upscale / Super-Res:** Uses multi-frame RAW merging + upscaling to output 50MP-sized images from `12.6 MP` binned frames without needing `0x8001`.
- **GCam Custom Session Mode:** Builds that allow setting a custom `Session ID` (`0x8001` / `32769`) + vendor session tags can target physical IDs `2`/`3`/`4` directly once paired with the KernelSU privileged-app property allowlist.

---

## 4. Verified Working Implementation (ColorOS 17)

Live testing on ColorOS 17 (`10.116.141.65`) with **Open Camera** (`net.sourceforge.opencamera`) established the following:

1. **Why `0x8001` Failed for Third-Party Clients:**
   - Setting `com.oplus.is.sdk.camera.package = 1` triggered OPlus CameraUnit SDK signature authentication in `libcsextimpl.so` (`afterEndConfigure:600: uses cameraUnit but authentication fails`).
   - Using `operatingMode = 0x8001` without CameraUnit authentication failed in `endConfigureLocked:951` with `Function not implemented (-38)` (`-ENOSYS`), for both `JPEG` (`0x21`) and `YUV_420_888` (`0x23`) streams.
   - Dumping stock `com.oplus.camera` in Hi-Res mode via `dumpsys media.camera` confirmed that `0x8001` never uses `JPEG` streams at all—only `YUV_420_888` (`0x23`), `RAW_SENSOR` (`0x20`), and `RAW10` (`0x25`).

2. **Why `opMode = 0` + `JPEG` Fell Back to `1920×1440`:**
   - Under `operatingMode = 0` (`SESSION_REGULAR`), `configureStreamsChecked` succeeded (`ret=true`) for `8192×6144 JPEG`, but the HAL encoded the `1920×1440` preview buffer instead of switching the sensor to full-res QCFA.

3. **What Worked (`8192×6144` / 50.33 MP Output):**
   - **KernelSU (`module/post-fs-data.sh` & `module/service.sh`):**
     - Kept `SystemCamera = com.oplus.camera` intact while patching `[OemRequestAvailableCapabilities]` (`SystemCamera = 0; 0; 0; 0; 0; 0;`).
     - Added `;net.sourceforge.opencamera` to `EngineerMode` (`[PackageName Group]`) and added `[OtherCamSensorSettingMap]` entries (`8192; 6144`, `8000; 6000`, `9248; 6944`, `6560; 4928` → `0x0; 0`).
     - Allowlisted `net.sourceforge.opencamera` via `resetprop` in `ro.camera.privileged.3rdpartyApp`, `vendor.camera.aux.packagelist`, and `persist.vendor.camera.privapp.list`.
   - **LSPosed (`lsposed/.../Camera50MPHook.java`):**
     - Kept `operatingMode = 0` (`SESSION_REGULAR`) and injected `com.oplus.ultra.resolution.mode = 1` on capture requests.
     - Transparently hooked `ImageReader.newInstance` (`> 4640px` `JPEG` → `YUV_420_888`) and `acquireLatestImage`/`acquireNextImage` + `SurfaceImage`/`SurfacePlane` to convert the `8192×6144` `YUV_420_888` frame to JPEG in-place, so Open Camera saves `8192×6144` (`10.3 MB`) natively with EXIF/GPS metadata.

4. **Solution B Test Result (ColorOS 17):**
   - Patching `camera.qcom.so` at `0x40c574` (`Skip adding SWRemosaic QCFA Capability - Special Sensor` → `Adding XCFA Capability with SWRemosaic`) and `com.qti.chi.override.so` at `0x32ee14` (`FillMetadataByMaxOperation` tag deletion) did not populate `ULTRA_HIGH_RESOLUTION_SENSOR` or `availableStreamConfigurationsMaximumResolution` (`0xd0014`) in `dumpsys media.camera`, because `0xd0014` is gated separately in `InitializeStaticMetadataPool` (`0x33e4e8` / `0x341690`).
