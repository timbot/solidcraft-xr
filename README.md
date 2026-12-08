# SolidCraft XR

A native **Android XR** (**Jetpack Compose for XR + Jetpack SceneCore**) 3D CAD viewer for [SolidCraft](https://solidcraft.io/) `.sc` designs, paired with a wireless macOS companion bridge for live hot-reloading. Tested on **XREAL Aura** optical see-through Android XR glasses.

## Features

* **Home Space Project Browser:** Launches as a multitasking Android XR window (`XR_ACTIVITY_START_MODE_HOME_SPACE`) displaying your SolidCraft `.sc` designs with embedded thumbnails, search/filters, and offline caching.
* **Full Space 3D SceneCore Viewer:** Tapping a model transitions into Full Space (`requestFullSpace()`), spawns the exported `.glb` centered on its geometric pivot (`GltfModel` / `GltfModelEntity`), and floats a movable `SpatialPanel` HUD.
* **Walk-Around & Multimodal Controls:**
  * **6DoF Room-Scale Walk-Around:** Inspect assemblies at **True 1:1 Scale** or **Fit-to-View (~45 cm)**.
  * **Floor-Surface Planting:** Tap **Floor** on the viewer HUD to detect a real-world floor plane via ARCore for Jetpack XR (`Plane.subscribe` + `AnchorSpace`) and plant the model upright and flush on the floor. Scaling keeps the base locked flush to the floor; 1-hand pinch slides across the floor and 2-hand pinch spins & scales. Tap **Unplant** anytime to detach back to free-floating 3D.
  * **Dual-Hand Gestures** (`androidx.xr.arcore.Hand`): Single-hand thumb+index pinch to grab/move; two-hand pinch to simultaneously **scale, 3D twist-rotate, and pan**. Gestures pause automatically while dragging or tapping the floating HUD.
  * **Bluetooth Gamepad & Keyboard Fly Controls:** Left stick / `WASD` to fly, right stick / D-pad to orbit, triggers / `Q`/`E` for altitude, bumpers / `+`/`-` to scale, `Y`/`R` to reset pose, `X`/`1` to toggle 1:1 scale, `B`/`Esc` to return to Home Space.
* **Wireless-First, Offline Cache & Live Hot-Reload:**
  * Zero-config Wi-Fi discovery via macOS Bonjour (`_solidcraft-xr._tcp.`) ↔ Android `NsdManager`, plus remembered/manual host entry.
  * **On-Device Offline Cache:** Any model you open is automatically stored locally on the headset (GLB, thumbnail, and bounding-box metadata). When off-network or away from the bridge, cached models load instantly from device storage—no bridge connection required—and cache size/cleanup is available from the Bridge & Cache dialog.
  * Watching your `.sc` files on macOS triggers headless `.glb` re-export via `solidcraft-cli` and hot-swaps the 3D mesh in place over WebSocket without disturbing your current position, rotation, or scale.

---

## Repository Structure

```text
solidcraft-xr/
├── bridge/    # macOS companion server (FastAPI + WebSocket + Bonjour + watchfiles)
└── android/   # Native Android XR app (Kotlin + Jetpack Compose for XR + SceneCore)
```

---

## Prerequisites

* **macOS host:** [SolidCraft](https://solidcraft.io/) installed (`/Applications/SolidCraft.app`, with `solidcraft-cli`), and [`uv`](https://docs.astral.sh/uv/) (Python 3.11+).
* **Android build toolchain:** JDK 17 and Android SDK (`compileSdk = 36`, `minSdk = 34`).
* **Device:** An Android XR device running API 34+ (e.g., XREAL Aura) on the same Wi-Fi network as your Mac.

---

## Quick Start

### 1. Start the macOS Companion Bridge
```bash
cd bridge
./run.sh
```
By default the bridge listens on `0.0.0.0:8765`, advertises via Bonjour, reads SolidCraft's recent designs (`~/Library/Application Support/SolidCraft/app.ron`), and scans `~/repos`, `~/scratch`, `~/Documents`, and `~/Desktop` for `.sc` files.

Optional flags:
```bash
./run.sh --port 8765 --watch ~/path/to/more-designs
```

### 2. Build & Install the Android XR App
Create `android/local.properties` pointing to your Android SDK (if not already present):
```properties
sdk.dir=/Users/<you>/Library/Android/sdk
```
Then build and install:
```bash
cd android
./gradlew :app:assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

### 3. View Models Wirelessly
1. Make sure your Mac and Android XR device are on the same Wi-Fi network and `bridge/run.sh` is running.
2. Launch **SolidCraft XR** on the device—it automatically discovers your Mac via Bonjour (or tap the server status pill in the top-right to enter a hostname/IP manually).
3. Select any `.sc` design to enter Full Space and inspect it in 3D. Save changes in SolidCraft to watch the model hot-reload live.

---

## License

[MIT](LICENSE)
