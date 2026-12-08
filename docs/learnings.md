# Engineering Learnings & Pitfalls (OnePlus 12 / OxygenOS 16 / ColorOS 17)

Consolidated technical notes and gotchas discovered while building and testing the KernelSU system-camera unlock and LSPosed 50MP (`QCFA`) module on OnePlus 12 (`waffle` / `lanai`, Project `22825`).

---

## 1. KernelSU, Mount Namespaces & `/odm` Config Patching

- **Global mount namespace (`su -mm`):** Running `mount --bind` from a normal `su -c` shell only mounts inside that shell's isolated namespace; `vendor.camera-provider` and `cameraserver` will not see it. Always use `su -mm` for live bind-mount testing.
- **`sed -i` breaks active bind-mounts:** `sed -i` creates a new inode and renames it, leaving an existing `mount --bind` pointing to the old unlinked inode. Always `umount` → edit → `mount --bind` (or edit a `.tmp` file and re-mount).
- **SELinux context on `/odm/etc/camera/`:** The bind-mounted `CameraHWConfiguration.config` must have `0644`, `0:0`, and `u:object_r:vendor_configs_file:s0` (`chcon`) so `vendor.camera-provider` can read it.
- **Duplicate `SystemCamera =` keys in `CameraHWConfiguration.config`:**
  - `[PackageName Group]` has `SystemCamera = com.oplus.camera` (line `105`).
  - `[OemRequestAvailableCapabilities]` has `SystemCamera =  0;  0;  0;  1;  0; 1;` (line `776` on OxygenOS 16, line `781` on ColorOS 17).
  - Matching `SystemCamera =` broadly overwrites `com.oplus.camera` and breaks stock camera privileges; always match `SystemCamera[[:space:]]*=[[:space:]]*0;`.
- **OTA resilience:** OxygenOS 16 → ColorOS 17 shifted lines in `CameraHWConfiguration.config` and shifted `camera.qcom.so` offsets by `-0x1010`. Generating the patched config dynamically from `/odm/etc/camera/CameraHWConfiguration.config` in `post-fs-data.sh` survives OTAs cleanly.

---

## 2. Android Camera2 Framework & OPlus `cameraserver` Internals

- **`CameraCharacteristics.get()` returns fresh `StreamConfigurationMap` instances:** Tagging the `StreamConfigurationMap` inside `CameraManager.getCameraCharacteristics()` does not tag the instance the app later retrieves. Hook `CameraCharacteristics#get` directly and propagate the `camId` via `WeakHashMap`.
- **Java + Native privileged checks:**
  - Java client-side size validation (`CameraDeviceImpl.checkPrivilegedAppList`) delegates to `OplusCameraManager.isPrivilegedApp`, which can be bypassed in LSPosed.
  - Native `cameraserver` (`libcsextimpl.so`) checks `ro.camera.privileged.3rdpartyApp` (`;`-delimited), `vendor.camera.aux.packagelist` (`,`-delimited), and `persist.vendor.camera.privapp.list` (`,`-delimited), which must be set via KernelSU `resetprop`.
- **CameraUnit SDK authentication trap:** `com.oplus.is.sdk.camera.package` (`0x80ec0015`) is type `0` (`byte`), not `int32`. Setting it causes `OplusCameraManager.parseSessionParameters` to call `setIsCameraUnitSession(true)`, which fails in `libcsextimpl.so` (`afterEndConfigure:600: uses cameraUnit but authentication fails`).

---

## 3. OPlus / Qualcomm HAL (`camera.qcom.so` & `com.qti.chi.override.so`)

- **`OpenUltraHighResForXts = true` is a no-op** on normal OxygenOS/ColorOS boots (evaluated only under GSI/XTS mode).
- **CamX `exposeFullSizeForQCFA` is stripped** from `libcamxsettingsmanager.so` (only `enableSensorRemosaic` and `remosaicType` remain).
- **Why `ULTRA_HIGH_RESOLUTION_SENSOR` is absent:**
  - `camera.qcom.so` (`0x40c5b8` on ColorOS 17) logs `Skip adding SWRemosaic QCFA Capability - Special Sensor` when `QCFARemosaicType = 1` (hardware/in-sensor remosaic).
  - Even when bypassing that branch, `availableStreamConfigurationsMaximumResolution` (`0xd0014`) and `pixelArraySizeMaximumResolution` (`0xf000c`) are gated separately inside `InitializeStaticMetadataPool` (`0x33e4e8` / `0x341690`).
  - `com.qti.chi.override.so` (`FillMetadataByMaxOperation` at `0x32ee00`) only strips existing `*MaximumResolution` tags during logical-camera consolidation.
- **Why `0x8001` fails for 3rd-party apps:**
  - `operatingMode = 0x8001` (`CUSTOM 32769`) returns `Function not implemented (-38)` (`-ENOSYS`) in `endConfigureLocked:951` for third-party clients, even with `YUV_420_888` streams.
  - Dumping stock `com.oplus.camera` in Hi-Res mode confirmed `0x8001` never uses `JPEG` (`0x21`) streams—only `YUV_420_888` (`0x23`), `RAW_SENSOR` (`0x20`), and `RAW10` (`0x25`).
- **Simultaneous 50MP `JPEG` + `RAW_SENSOR` fails:** Configuring two `8192×6144` streams (`fmt=256` + `fmt=32`) leaves the HAL `UNCONFIGURED`.
- **Why `opMode = 0` + `JPEG` encodes `1920×1440`:** Under `SESSION_REGULAR` (`0`), `configureStreamsChecked` succeeds for `8192×6144 JPEG`, but the HAL encodes the `1920×1440` preview buffer instead of switching the sensor to QCFA.
- **Working combination (`8192×6144` / 50.33 MP):** `opMode = 0` + `YUV_420_888` (`fmt=35`) + `com.oplus.ultra.resolution.mode = 1` + `[OtherCamSensorSettingMap]` (`8192; 6144; 0x0; 0`) + `EngineerMode` allowlist in `CameraHWConfiguration.config`.

---

## 4. LSPosed / Vector & `ImageReader` Bridge Engineering

- **Separate `ImageReader` redirection hangs the host app:** Swapping an app's `Surface` for a hook-owned `ImageReader` captures the `8192×6144` frame, but leaves the app's own `OnImageAvailableListener` waiting forever.
- **In-place `ImageReader` hook solves app integration:** Hook `ImageReader.newInstance` (`> 4640px` `JPEG` → `YUV_420_888`) and `acquireLatestImage`/`acquireNextImage` to convert `YUV_420_888` → `NV21` → JPEG in-memory, returning `ImageFormat.JPEG` from `getImageFormat()`/`Image.getFormat()`.
- **`Image.Plane` has a package-private constructor:** Subclassing `Image.Plane` fails at compile time. Instead, return `new Image.Plane[]{ origPlanes[0] }` (a real `ImageReader$SurfaceImage$SurfacePlane`) and hook `SurfacePlane.getBuffer()`, `getRowStride()`, and `getPixelStride()`, using a `ThreadLocal<Boolean>` guard so the hook's own `yuv420ToNv21()` read sees the raw YUV planes.
- **Vector (LSPosed) CLI & logging:**
  - `/data/adb/lspd/cli modules enable <pkg>` and `/data/adb/lspd/cli scope set <pkg> <target>/0` configure modules scriptably.
  - `XposedBridge.log(...)` persists cleanly to `/data/adb/lspd/log/modules_*.log` even when `logcat` buffers wrap.
