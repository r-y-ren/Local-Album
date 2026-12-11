# LocalAlbum PC companion

[中文](PC_COMPANION_GUIDE.md)

The companion runs photo and video AI on a computer you control, using local ONNX Runtime (CPU, NVIDIA CUDA, Windows DirectML, or Apple CoreML). It does not call a cloud inference API, and it does not keep your media files.

**Minimum phone client: Full `0.4.0-rc.1` (versionCode 8).** Older Full builds, including stable 0.3.1, and every Lite build have no **局域网电脑全量 AI 升级** (LAN full AI upgrade) screen and cannot connect to this companion. The Android UI is Chinese; the labels below are the words on screen.

> The current pre-release is **[v0.4.0-rc.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.4.0-rc.1)** and is not fully tested. That Release carries the Full phone APK and the web companion archive. Download those two files. Cloning the source tree is not required.
>
> Stable 0.3.1 does not include this companion. Keep the APK and the companion archive from the same pre-release. Source-tree steps are under [Local testing](#local-testing).

The console looks like this:

| Dashboard and progress | Offline models | Phone connection |
| :--: | :--: | :--: |
| <img src="../Renderings/Web%20Console%20Dashboard.jpg" alt="Dashboard and progress" width="320" /> | <img src="../Renderings/Web%20Console%20Models.jpg" alt="Offline model slots" width="320" /> | <img src="../Renderings/Web%20Console%20Connect.jpg" alt="Wi-Fi and USB connection" width="320" /> |

Matching phone screens:

| Portable storage and cold archive | LAN full AI upgrade | Phone and portable albums |
| :--: | :--: | :--: |
| <img src="../Renderings/Portable%20Volumes.jpg" alt="Portable storage and shared volumes" width="240" /> | <img src="../Renderings/Companion%20Upgrade.jpg" alt="LAN companion upgrade" width="240" /> | <img src="../Renderings/Albums%20Portable.jpg" alt="Local and portable albums" width="240" /> |

---

## What the Release contains

On **this version’s** Release page, not an older one, download:

| File | Where it goes |
| --- | --- |
| The APK whose name contains `fullRelease` and whose version is at least `0.4.0-rc.1` | The phone |
| The web companion archive | The computer. After unpacking it, `LocalAlbum.py` is in that folder, and this pre-release’s offline models are in `dist/model_packages/` |

Both files come from the same Release. The `lite` APK cannot connect to the computer.

The computer also needs Python 3.10 or newer to run the unpacked companion. Git is not required. `ffmpeg` is only for video transcripts. `adb` is only for USB. Wi-Fi photo recognition needs neither. The phone and the computer use the same Wi-Fi, or a USB cable. A guest network that isolates clients will not connect.

---

## Step 1. Install the phone app

1. Download the Full APK (`0.4.0-rc.1` or newer) from this version’s Release and install it on the phone. If Android asks about an unknown source, allow it once. After install, confirm the app version is at least `0.4.0-rc.1`.
2. Open LocalAlbum and allow Photos and videos (Android 13+) or all-files access (Android 10–12).
3. Open **设置 → 扫描文件夹根目录** (Settings → scan-folder roots), tap `+ DCIM` or `+ Pictures`, and wait for thumbnails.
4. Turn on **仅由电脑执行 AI 识别** (PC-only AI) on that screen if the phone should only ingest files and build thumbnails.

Do not start an upgrade before the computer is running.

---

## Step 2. Start the companion on the computer

1. Download the companion archive from the same Release and unpack it somewhere permanent, such as `Documents/LocalAlbum`.
2. Install [Python 3.10+](https://www.python.org/downloads/). On Windows, check **Add python.exe to PATH**. Open a new terminal and run `py -3 --version` (Windows) or `python3 --version` (macOS and Linux). The version is 3.10 or newer.
3. Enter the unpacked folder (the one that contains `LocalAlbum.py`) and install the companion.

   Windows PowerShell:

   ```powershell
   py -3 -m venv .venv
   .\.venv\Scripts\Activate.ps1
   python -m pip install -e "./pc_scanner[server,imaging]"
   ```

   If activation is blocked, run `Set-ExecutionPolicy -Scope CurrentUser RemoteSigned` and activate again.

   macOS and Linux:

   ```bash
   python3 -m venv .venv
   source .venv/bin/activate
   python -m pip install -e "./pc_scanner[server,imaging]"
   ```

4. With `(.venv)` showing, install **one** ONNX Runtime:

   | Computer | Command |
   | --- | --- |
   | NVIDIA GPU | `python -m pip install onnxruntime-gpu` |
   | CPU only | `python -m pip install onnxruntime` |
   | Windows iGPU or AMD, using DirectML | `python -m pip install onnxruntime-directml` |

5. Start it:

   ```bash
   python LocalAlbum.py
   ```

The terminal prints `http://127.0.0.1:8765`, a LAN address, and the device, then opens a browser. Check:

- The device line says CUDA, DirectML, Apple MPS, or CPU. If it says onnxruntime is missing, install it in this `.venv` and start again.
- **离线 AI 模型** (Offline models) lists the models from the archive. If the page is empty, check `dist/model_packages/` and download the archive again from the same Release. Larger PC models can be exported with `scripts/export_pc_model_suite.py` inside the archive.
- If the port changed, the banner prints the new one. Use that port on the phone.

Leave the window open. Closing the browser does not stop the server. Stop it with **Ctrl+C**.

Optional flags: `--device auto|cpu|cuda|directml|mps`, `--port`, `--model-dir`, `--no-browser`.

---

## Step 3. Let the phone reach the computer

### Same Wi-Fi

1. Join the phone and the computer to the same router.
2. Open **手机连接** (Phone connection) and click **一键复制** (Copy) under **Wi-Fi 局域网连接**.
3. If Windows asks about the firewall, allow Python on private networks.

### USB cable

The first text package is about 780 MB or larger. A cable is steadier for that transfer.

1. On the phone, tap the build number under **Settings → About phone** until developer options appear, turn on **USB debugging**, and allow this computer.
2. Install Android Platform-Tools so `adb devices` lists one `device`. Windows: `winget install Google.PlatformTools`. macOS: `brew install android-platform-tools`. Debian/Ubuntu: `sudo apt install adb`.
3. In the browser, click **刷新设备** (Refresh devices), then **一键开启 USB 转发** (Start USB forwarding).
4. On the phone, paste the page’s `http://127.0.0.1:8765` (use the port shown there), not the computer’s LAN address.

On Tailscale, Headscale, or WireGuard, paste the computer’s tunnel address, such as `http://100.x.x.x:8765`. Public names and public IPs are refused.

---

## Step 4. Run the first recognition

1. On the phone, open **设置 → 局域网电脑全量 AI 升级**.
2. Paste the address into **电脑伴侣服务地址** (companion address).
3. Tap **LAN 全量升级**.

The first run downloads `text_package.zip` (about 780 MB or larger) onto the phone. Later runs with the same semantic model skip that download.

Progress appears on the phone card and on the computer **概览与进度** (Dashboard). Switch the corner control to **手机远程** (Phone upgrade). **自动** (Auto) shows the same run when nothing local is scanning.

After it finishes, the phone can search by text, scene, or a natural-language query. Semantic search keeps working with the computer off once the text package is stored. New photos, people, and video transcripts need another upgrade while the computer is running.

**家庭 Wi-Fi 且充电时自动升级** (auto-upgrade on home Wi-Fi while charging) starts later runs on its own.

For video transcripts, install `ffmpeg` and confirm `ffmpeg -version` in a new terminal. Windows: `winget install Gyan.FFmpeg`.

---

## Later sessions

Keep the unpacked folder.

```bash
cd /path/to/unpacked/companion
source .venv/bin/activate          # Windows PowerShell: .\.venv\Scripts\Activate.ps1
python LocalAlbum.py
```

Tap **LAN 全量升级** again, or wait for the charging auto-upgrade.

---

## Optional: a USB drive or a NAS

Leave **便携库目录** (Portable library folders) empty when the computer is only recognizing photos that already live on the phone.

1. Plug the drive into the computer, or mount the NAS folder there.
2. Open **便携库目录**, click **浏览…** (Browse), choose the folder, and click **添加库** (Add library).
3. On **概览与进度**, run **全量扫描** (Full scan). Later additions use **增量扫描** (Incremental scan).
4. The folder then contains a read-only `.localalbum/`.
5. On the phone, open **设置 → 外置存储与共享卷** and tap **探测并挂载外置库 / NAS** (discover and mount).
6. Photos can filter **全部来源 / 仅本机 / 仅外置** (all sources / this phone / portable only). Unplugging hides that library; reconnecting restores it.
7. **迁移本机照片到外置卷（冷归档）** (cold archive), or a long-press and **归档** (Archive), moves originals onto the external volume and keeps tags, faces, and semantic vectors.

**压缩快照** (Compact snapshot) folds renamed people and other phone-side edits back into the snapshot.

After a model change, click **保存并热重载模型** (Save and hot-reload models). Ignore rules follow the phone and skip directories that contain `.nomedia`. Package fields are in the [model package specification](MODEL_PACKAGE_SPEC.md).

---

## When a step stops

| What you see | What to do |
| --- | --- |
| The Release has no companion archive | Open the pre-release [v0.4.0-rc.1](https://github.com/r-y-ren/Local-Album/releases/tag/v0.4.0-rc.1). The release marked Latest is the stable build and does not include this companion |
| The phone has no LAN-upgrade card | The client is older than Full `0.4.0-rc.1`, or Lite is installed. Install the `fullRelease` APK from the same Release as the companion |
| **离线 AI 模型** is empty | Check that `dist/model_packages/` contains model files. If it does not, download the companion archive from the same Release again |
| The banner says onnxruntime is missing | Install one ONNX Runtime in the unpacked folder’s `.venv`, then start again |
| The address is rejected | Use `127.0.0.1`, `.local` / `.lan`, a LAN address, or `100.64.0.0/10`. Public addresses are refused |
| The address looks right and still fails | `python LocalAlbum.py` is still running, the firewall allows private networks, the phone is not on an isolated guest Wi-Fi, and the port matches the banner |
| USB forwarding cannot find adb | Install Platform-Tools, run `adb devices` in a new terminal, and accept USB debugging on the phone |
| A video has no transcript | The speech model is listed, and `ffmpeg -version` works in that terminal |
| The first upgrade is slow | The text package is about 780 MB or larger. Use USB or 5 GHz Wi-Fi once; the phone keeps the file |

---

## Local testing

This section is for running the source tree. The user install is the pre-release archive above, not a clone of the repository.

From the repository root, the folder that contains `LocalAlbum.py`:

```bash
python3 -m venv .venv
source .venv/bin/activate          # Windows: py -3 -m venv .venv, then .\.venv\Scripts\Activate.ps1
python -m pip install -e "./pc_scanner[server,imaging]"
python -m pip install onnxruntime    # NVIDIA: onnxruntime-gpu. DirectML: onnxruntime-directml
python -m pip install torch open_clip_torch transformers huggingface_hub
```

The export script does not build the OCR package. The current file is on the [v0.3.0 Release](https://github.com/r-y-ren/Local-Album/releases/download/v0.3.0/ppocr-v6det-v5rec.zip), about 21 MB:

```bash
mkdir -p dist/model_packages
curl -fL -o dist/model_packages/ppocr-v6det-v5rec.zip \
  https://github.com/r-y-ren/Local-Album/releases/download/v0.3.0/ppocr-v6det-v5rec.zip
python scripts/export_pc_model_suite.py --out-dir dist/model_packages all
```

Add `--hf-endpoint https://hf-mirror.com` when Hugging Face is hard to reach. In Windows PowerShell, download with `curl.exe`. Start `python LocalAlbum.py` after all four exports print `[OK] Wrote model package`. The semantic model can exceed 2 GB and is then written as a directory with `manifest.json`, which the console loads. Leave about 20 GB free. Do not start the phone upgrade if the export failed.

Until the Release exists, install a Full build from this source tree on the phone. Do not pair an older published APK with this local companion. Connecting and upgrading then follow steps 3 and 4 above.
