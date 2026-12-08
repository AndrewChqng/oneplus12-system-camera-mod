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

## 2. 50MP / Full-Resolution Research & Solutions

See [`docs/50mp-research.md`](docs/50mp-research.md) for the full binary & framework analysis, including:
- Why `OpenUltraHighResForXts = true` does not expose `ULTRA_HIGH_RESOLUTION_SENSOR` on OxygenOS/ColorOS.
- How `camera.qcom.so` and `com.qti.chi.override.so` (`FillMetadataByMaxOperation`) strip `*MaximumResolution` tags.
- How stock `OplusCamera` actually captures 50MP (`Mode[14] = 0x8001` QCFA + `com.oplus.ultra.resolution.mode`).
- Three concrete implementation paths (Hybrid KernelSU + LSPosed module, HAL `.so` binary patch, and GCam session/upscale workarounds).
