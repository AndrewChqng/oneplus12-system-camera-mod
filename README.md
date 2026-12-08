# OnePlus 12 System Camera Unlock & 50MP Research (`waffle` / `lanai`)

A KernelSU module that unlocks `SYSTEM_CAMERA`-restricted lenses (Telephoto ID `4` and Logical Multi-Camera ID `5`) for third-party Camera2 apps on OxygenOS / ColorOS, paired with reverse-engineering notes on how 50MP/48MP/64MP (`QCFA`) output works and how to expose it to third-party apps.

> [!NOTE]
> Reverse-engineering analysis and module scaffolding were assisted by Antigravity (Google DeepMind). Experimental/root modification — use at your own risk.

---

## Camera HAL Topology (Project `22825`)

Verified from `dumpsys media.camera` (`android.hardware.camera.provider.ICameraProvider/vendor_qti/0-0`), all 6 devices report `LEVEL_3`:

| ID | Role | Facing | Aperture | Focal Length | Binned Stream Max | Native Sensor (`SensorModeTable`) | Default `SYSTEM_CAMERA` |
| :--- | :--- | :--- | :--- | :--- | :--- | :--- | :--- |
| **0** | Logical (`3`, `2`) | Back | `f/1.6` | `6.06 mm` | `4096×3072` (12.6 MP) | `8192×6144` | No |
| **1** | Physical (Front) | Front | `f/2.4` | `3.23 mm` | `3280×2464` (8.1 MP) | `6560×4928` (32.3 MP) | No |
| **2** | Physical (Main LYT-808) | Back | `f/1.6` | `6.06 mm` | `4096×3072` (12.6 MP) | `8192×6144` (50.3 MP) | No |
| **3** | Physical (Ultrawide IMX581) | Back | `f/2.2` | `2.62 mm` | `4000×3000` (12.0 MP) | `8000×6000` (48.0 MP) | No |
| **4** | Physical (Telephoto OV64B40) | Back | `f/2.6` | `13.30 mm` | `4624×3472` (16.1 MP RAW) / `4096×3072` (JPEG) | `9248×6944` (64.2 MP) | **Yes** |
| **5** | Logical (`3`, `2`, `4`) | Back | `f/1.6` | `6.06 mm` | `4096×3072` (12.6 MP) | `8192×6144` | **Yes** |

---

## 1. System Camera Unlock (KernelSU Module)

### Cause
`/odm/etc/camera/CameraHWConfiguration.config` flags Cameras `4` and `5` with `SYSTEM_CAMERA` under `[OemRequestAvailableCapabilities]`:

```ini
[OemRequestAvailableCapabilities]
    #3rd app can't access system camera
    SystemCamera =  0;  0;  0;  1;  0; 1;
```

Android's `libcameraservice.so` blocks any app without `android.permission.SYSTEM_CAMERA` from opening these devices.

### Fix (`module/`)
[`module/post-fs-data.sh`](module/post-fs-data.sh) copies `/odm/etc/camera/CameraHWConfiguration.config` at boot, sets:

```ini
    SystemCamera =  0;  0;  0;  0;  0; 0;
```

restores `0644` + `u:object_r:vendor_configs_file:s0` SELinux context, and bind-mounts it over `/odm/etc/camera/CameraHWConfiguration.config` before `vendor.camera-provider` starts.

### Installation
1. Zip the contents of `module/` (so `module.prop` and `post-fs-data.sh` are at the zip root) and flash in KernelSU Manager, **or** copy `module/` to `/data/adb/modules/unlock-system-camera/` and `chmod 0755 post-fs-data.sh`.
2. Reboot (or apply live in the global mount namespace with `su -mm`, then restart `vendor.camera-provider` and `cameraserver`).

### Verification
Run `su -c "dumpsys media.camera"` and confirm:
- `Number of public camera devices visible to API1` increases from `3` to `4`.
- `SYSTEM_CAMERA` is no longer listed in `android.request.availableCapabilities` for Camera `4` or Camera `5`.

---

## 2. 50MP / Full-Resolution Mode (KernelSU + LSPosed)

Verified working on **ColorOS 17** with **Open Camera** (`net.sourceforge.opencamera`), producing native **`8192×6144` (50.33 MP)** JPEGs from lens ID `2`.

### How It Works
- **KernelSU (`module/post-fs-data.sh` & `module/service.sh`):**
  - Patches `/odm/etc/camera/CameraHWConfiguration.config` to add target packages to `EngineerMode` (`[PackageName Group]`) and `[OtherCamSensorSettingMap]` (`8192×6144`, `8000×6000`, `9248×6944`, `6560×4928` → `opMode 0x0`, sensor setting `0`).
  - Uses `resetprop` at boot to allowlist target packages in `ro.camera.privileged.3rdpartyApp`, `vendor.camera.aux.packagelist`, and `persist.vendor.camera.privapp.list`.
- **LSPosed (`lsposed/`, package `com.andrewchqng.op12camera50mp`):**
  - Bypasses `OplusCameraManager.isPrivilegedApp` in Java.
  - Injects full-res sizes into `StreamConfigurationMap` for physical cameras `1` (`6560×4928`), `2` (`8192×6144`), `3` (`8000×6000`), and `4` (`9248×6944`).
  - Transparently bridges `> 4640px` `JPEG` `ImageReader`s through `YUV_420_888` (`fmt=35`) under `operatingMode = 0` with `com.oplus.ultra.resolution.mode = 1`, converting the captured `YUV_420_888` frame back to JPEG inside the app's own `ImageReader`.

### Build & Enable LSPosed Module
```bash
./lsposed/build_apk.sh
adb install -r lsposed/op12-camera-50mp-lsposed.apk
```
Enable **OP12 50MP Camera** in LSPosed / Vector and scope it to **`net.sourceforge.opencamera`**.

See [`docs/50mp-research.md`](docs/50mp-research.md) for the full reverse-engineering notes and test findings, and [`docs/learnings.md`](docs/learnings.md) for consolidated engineering learnings and pitfalls.
