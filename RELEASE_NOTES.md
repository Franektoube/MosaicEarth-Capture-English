# Release Notes

## v0.4.2 — 29 November 2026

- **Universal external GNSS RTK support across 5 transports**: connect virtually any RTK/GNSS receiver over **Bluetooth Classic SPP**, **Bluetooth LE GATT** (Nordic UART, u-blox SPS, Microchip Transparent UART, HM-10), **USB-C OTG Serial** (CDC-ACM, CP210x, FTDI, CH340), **Wi-Fi / LAN TCP**, or **Android Mock Location** (streaming standard NMEA `GGA`+`GST` or Emlid/RTKLIB `LLH`).
- **Built-in NTRIP v1/v2 client**: discover mountpoints live from any NTRIP Sourcetable (sorted by distance), stream periodic VRS `$GPGGA` updates, connect with optional TLS, and inject bidirectional RTCM3 corrections straight into USB-C, BLE, Bluetooth SPP or TCP receivers.
- **3D IMU Lever Arm compensation & offline calibration**: brand-neutral presets plus user-saved custom Lever Arm profiles with editable latency compensation, honest vertical datum tagging (`EPSG:4979` ellipsoidal vs `UNKNOWN_MSL`), and an offline OpenSfM self-calibration script (`tools/calibrate_lever_arm.py`).
- **Photogrammetry Camera2 controls & RTK auto-shutter**: rear physical lens selector, Electronic Image Stabilization disabled for rigid intrinsics, AF Lock toggle, and 3D distance-triggered RTK shooting mode (`RTK_DISTANCE`).
- **End-to-end EXIF + XMP RTK metadata & Cloud `geo.txt` staging**: embeds high-precision DMS EXIF GPS + XMP (`Camera:GPSXYAccuracy/ZAccuracy`, `drone-dji:Rtk*`, `mosaicearth:*`), records `.rtktrack.csv` tracks for video extraction, exports OpenDroneMap `geo.txt` + `session_raw.csv` ZIP archives, and automatically stages `geo.txt` + `EPSG:4979` into MosaicEarth Cloud (`NodeODX`).

## v0.4.1 — 11 November 2026

- **Dedicated full-screen guided burst camera**: non-blocking shutter capture (`CAPTURE_MODE_MINIMIZE_LATENCY`) with real-time `ImageAnalysis` overlap estimation (`OverlapAnalyzer`) showing live frame-to-frame overlap percentage and movement guidance (`Ideal` / `Move a bit` / `Too fast — step back`) without blocking rapid photo sequences.
- **Offline 3D & GeoTIFF viewer reliability**: fixed Gaussian Splat (`.ply`, `.splat`, `.spz`), colored point cloud (`.ply`) and textured mesh (`.glb`) rendering inside Android WebView (`127.0.0.1` loopback asset bridge without WebWorker CORS deadlocks), automatic camera framing and axis orientation toggle.
- **End-to-end Brush Vulkan SH preservation**: calibrated SfM poses exported in COLMAP `PINHOLE` layout into the isolated `:brush` Vulkan service preserve spherical harmonics and sub-millimeter Gaussian scale fidelity when uploaded to MyEarth.

## v0.4.0 — 11 November 2026

- **Unified MosaicEarth dark-emerald interface**: redesigned Jetpack Compose UI aligned with MosaicEarth Web and Desktop.
- **Drone microSD & gallery import**: added multi-photo/video Android Photo Picker import and full folder / drone `DCIM` microSD import via Storage Access Framework (`OPEN_DOCUMENT_TREE`) preserving EXIF GPS coordinates.
- **Free on-device Photogrammetry (`€0`)**: native C++17 + OpenCV NDK incremental SfM (RootSIFT, five-point RANSAC, Schur bundle adjustment, WGS84 ENU georeferencing), rectified semi-global dense matching, Poisson/heightfield `.glb` textured mesh, DSM `.tif` and true GeoTIFF orthophoto `.tif` with configurable quality presets.
- **Free on-device 3D Gaussian Splatting (`€0`)**: automated camera calibration + Brush Vulkan GPU training on phone, with Surfel `.ply` fallback on devices without Vulkan compute.
- **Zero-cost MyEarth upload & optional MosaicEarth Cloud**: chunked SHA-256 verified upload of locally reconstructed assets to MyEarth (`€0` processing fee, uses account storage quota only), alongside optional cloud GPU reconstruction quotes (`NodeODX` and `COLMAP + OpenSplat`).
