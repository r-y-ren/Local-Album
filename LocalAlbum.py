#!/usr/bin/env python3
"""LocalAlbum 电脑伴侣一行启动入口（纯离线本地 ONNX · 可视化 Web 控制台）。

用法：
    python LocalAlbum.py

无需任何参数：自动识别 GPU/CPU、自动定位模型包目录与持久化配置、
自动启动局域网/USB 升级服务并打开浏览器控制台，其余操作全部在网页中可视化完成。
"""

from __future__ import annotations

import argparse
import json
import logging
import os
import shutil
import signal
import site
import socket
import sys
import threading
import time
import webbrowser
from pathlib import Path
from typing import Any, Sequence

_DLL_DIR_HANDLES: list[Any] = []


def _configure_windows_console_utf8() -> None:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(encoding="utf-8", errors="replace")
            except Exception:
                pass


def _register_cuda_dll_directories() -> list[str]:
    """Register CUDA / cuDNN / cuBLAS DLL directories on Windows before importing ORT."""
    if os.name != "nt" or not hasattr(os, "add_dll_directory"):
        return []
    candidates: list[Path] = []
    for env_key, env_val in os.environ.items():
        if env_key == "CUDA_PATH" or env_key.startswith("CUDA_PATH_"):
            candidates.append(Path(env_val) / "bin")
    cuda_root = Path("C:/Program Files/NVIDIA GPU Computing Toolkit/CUDA")
    if cuda_root.is_dir():
        for ver_dir in sorted(cuda_root.iterdir(), reverse=True):
            candidates.append(ver_dir / "bin")

    sp_roots: list[Path] = []
    try:
        sp_roots.extend(Path(p) for p in site.getsitepackages())
    except Exception:
        pass
    try:
        user_sp = site.getusersitepackages()
        if user_sp:
            sp_roots.append(Path(user_sp))
    except Exception:
        pass
    sp_roots.append(Path(sys.prefix) / "Lib" / "site-packages")
    for sp in sp_roots:
        nvidia_dir = sp / "nvidia"
        if nvidia_dir.is_dir():
            for pkg in nvidia_dir.iterdir():
                candidates.append(pkg / "bin")
                candidates.append(pkg / "lib")

    added: list[str] = []
    seen: set[str] = set()
    cur_path = os.environ.get("PATH", "")
    for cand in candidates:
        if not cand.is_dir():
            continue
        resolved = str(cand.resolve(strict=False))
        if resolved in seen:
            continue
        seen.add(resolved)
        try:
            _DLL_DIR_HANDLES.append(os.add_dll_directory(resolved))
            if resolved not in cur_path:
                cur_path = resolved + os.pathsep + cur_path
            added.append(resolved)
        except OSError:
            pass
    if added:
        os.environ["PATH"] = cur_path
    return added


def _ensure_ffmpeg_on_path() -> bool:
    """Locate ffmpeg/ffprobe in common install directories if not already on PATH."""
    if shutil.which("ffmpeg") and shutil.which("ffprobe"):
        return True
    extra_dirs: list[Path] = []
    if os.name == "nt":
        extra_dirs.extend(
            [
                Path("C:/ffmpeg/bin"),
                Path("C:/Program Files/ffmpeg/bin"),
                Path.home() / "scoop" / "shims",
            ]
        )
        local_app = os.environ.get("LOCALAPPDATA")
        if local_app:
            extra_dirs.append(Path(local_app) / "Microsoft" / "WinGet" / "Links")
    else:
        extra_dirs.extend([Path("/usr/local/bin"), Path.home() / ".local" / "bin"])

    cur_path = os.environ.get("PATH", "")
    for d in extra_dirs:
        if d.is_dir() and str(d) not in cur_path:
            cur_path = str(d) + os.pathsep + cur_path
    os.environ["PATH"] = cur_path
    return bool(shutil.which("ffmpeg") and shutil.which("ffprobe"))

REPO_ROOT = Path(__file__).resolve().parent
PC_SCANNER_SRC = REPO_ROOT / "pc_scanner" / "src"
if str(PC_SCANNER_SRC) not in sys.path:
    sys.path.insert(0, str(PC_SCANNER_SRC))

DEFAULT_HOST = "0.0.0.0"
DEFAULT_PORT = 8765
DEFAULT_CONFIG_PATH = Path.home() / ".localalbum-companion" / "config.json"


def detect_best_device() -> tuple[str, list[str], bool]:
    """Detect the best available local ONNX Runtime execution device.

    Returns `(device_name, available_providers, ort_installed)`.
    """
    try:
        import onnxruntime as ort  # type: ignore[import-not-found]

        if hasattr(ort, "preload_dlls"):
            try:
                ort.preload_dlls()
            except Exception:
                pass
        providers = list(ort.get_available_providers() or [])
    except ImportError:
        return "cpu", [], False
    except Exception:
        return "cpu", [], True

    if "CUDAExecutionProvider" in providers:
        return "cuda", providers, True
    if "DmlExecutionProvider" in providers:
        return "directml", providers, True
    if "CoreMLExecutionProvider" in providers:
        return "mps", providers, True
    return "cpu", providers, True


def _load_saved_console_config(config_path: Path) -> dict[str, Any]:
    if not config_path.is_file():
        return {}
    try:
        raw = json.loads(config_path.read_text(encoding="utf-8"))
        return raw if isinstance(raw, dict) else {}
    except Exception:
        return {}


def _is_port_available(host: str, port: int) -> bool:
    if port <= 0:
        return True
    if host in ("", "0.0.0.0", "127.0.0.1", "localhost"):
        probe = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        try:
            probe.settimeout(0.05)
            if probe.connect_ex(("127.0.0.1", port)) == 0:
                return False
        except OSError:
            pass
        finally:
            probe.close()

    bind_host = "0.0.0.0" if host in ("", "0.0.0.0") else host
    sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    try:
        if os.name == "nt" and hasattr(socket, "SO_EXCLUSIVEADDRUSE"):
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_EXCLUSIVEADDRUSE, 1)
        elif os.name != "nt":
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.bind((bind_host, port))
        return True
    except OSError:
        return False
    finally:
        sock.close()


def _arm_hard_exit_watchdog(timeout_seconds: float, exit_code: int = 0) -> None:
    def _force_exit() -> None:
        time.sleep(max(0.05, float(timeout_seconds)))
        for stream in (sys.stdout, sys.stderr):
            try:
                stream.flush()
            except Exception:
                pass
        os._exit(exit_code)

    threading.Thread(
        target=_force_exit,
        name="localalbum-hard-exit-watchdog",
        daemon=True,
    ).start()


def choose_port(host: str, preferred_port: int, *, explicit: bool) -> int:
    if explicit or _is_port_available(host, preferred_port):
        return preferred_port
    for candidate in range(preferred_port + 1, preferred_port + 21):
        if _is_port_available(host, candidate):
            return candidate
    return preferred_port


def _can_open_browser() -> bool:
    if os.environ.get("CI") or os.environ.get("SSH_CONNECTION"):
        return False
    if sys.platform.startswith("linux"):
        return bool(os.environ.get("DISPLAY") or os.environ.get("WAYLAND_DISPLAY"))
    return True


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="LocalAlbum.py",
        description="一键启动 LocalAlbum 纯离线电脑伴侣控制台（零必填参数）",
    )
    parser.add_argument("--host", default=DEFAULT_HOST, help="监听地址（默认 0.0.0.0）")
    parser.add_argument(
        "--port",
        type=int,
        default=None,
        help=f"监听端口（默认 {DEFAULT_PORT}，未显式指定且端口被占用时自动顺延）",
    )
    parser.add_argument(
        "--device",
        default="auto",
        choices=("auto", "cpu", "cuda", "directml", "mps"),
        help="推理设备（默认 auto：自动优先 CUDA / DirectML / MPS，否则 CPU）",
    )
    parser.add_argument(
        "--model-dir",
        default=None,
        help="本地离线 ONNX 模型包目录（默认读取上次配置或 dist/model_packages）",
    )
    parser.add_argument(
        "--tag-translations",
        default=None,
        help="可选本地静态 EN->ZH 标签对照 CSV 路径",
    )
    parser.add_argument(
        "--config",
        default=str(DEFAULT_CONFIG_PATH),
        help=f"控制台配置持久化路径（默认 {DEFAULT_CONFIG_PATH}）",
    )
    parser.add_argument(
        "--no-browser",
        action="store_true",
        help="启动后不自动打开浏览器",
    )
    parser.add_argument(
        "--log-level",
        default="WARNING",
        choices=("DEBUG", "INFO", "WARNING", "ERROR"),
        help="终端日志级别（默认 WARNING，保持界面整洁）",
    )
    return parser


def resolve_launch_options(args: argparse.Namespace) -> dict[str, Any]:
    config_path = Path(args.config).expanduser().resolve(strict=False)
    saved = _load_saved_console_config(config_path)
    saved_models = saved.get("models") if isinstance(saved.get("models"), dict) else {}

    auto_device, providers, ort_installed = detect_best_device()
    if args.device != "auto":
        device = args.device
    else:
        saved_dev = str(saved_models.get("device") or "").strip().lower()
        provider_map = {
            "cuda": "CUDAExecutionProvider",
            "directml": "DmlExecutionProvider",
            "mps": "CoreMLExecutionProvider",
            "cpu": "CPUExecutionProvider",
        }
        if saved_dev in provider_map and (
            saved_dev == "cpu" or provider_map[saved_dev] in providers
        ):
            device = saved_dev
        else:
            device = auto_device

    default_models_dir = REPO_ROOT / "dist" / "model_packages"
    if args.model_dir:
        model_dir = Path(args.model_dir).expanduser().resolve(strict=False)
    elif str(saved_models.get("modelDir") or "").strip():
        cand = Path(str(saved_models["modelDir"])).expanduser().resolve(strict=False)
        model_dir = cand if cand.is_dir() else default_models_dir
    else:
        model_dir = default_models_dir

    tag_csv = args.tag_translations or str(saved_models.get("tagTranslationsCsv") or "").strip() or None
    static_dir = REPO_ROOT / "pc_scanner" / "web" / "static"
    explicit_port = args.port is not None
    port = choose_port(args.host, int(args.port if explicit_port else DEFAULT_PORT), explicit=explicit_port)

    return {
        "host": args.host,
        "port": port,
        "port_shifted": (not explicit_port and port != DEFAULT_PORT),
        "device": device,
        "providers": providers,
        "ort_installed": ort_installed,
        "model_dir": model_dir,
        "tag_csv": tag_csv,
        "config_path": config_path,
        "static_dir": static_dir,
    }


def _print_banner(opts: dict[str, Any], lan_urls: list[str], actual_port: int) -> None:
    local_url = f"http://127.0.0.1:{actual_port}"
    dev_label = {
        "cuda": "CUDA GPU",
        "directml": "DirectML GPU",
        "mps": "Apple MPS",
        "cpu": "CPU",
    }.get(opts["device"], opts["device"])

    print()
    print("  ╔══════════════════════════════════════════════════════════╗")
    print("  ║        LocalAlbum 电脑伴侣 · 纯离线 ONNX 控制台         ║")
    print("  ╚══════════════════════════════════════════════════════════╝")
    print(f"  本机控制台 : {local_url}")
    if lan_urls:
        for idx, url in enumerate(lan_urls):
            prefix = "  局域网地址 :" if idx == 0 else "              "
            print(f"{prefix} {url}   (手机 Wi-Fi 填入此地址)")
    else:
        print(f"  局域网地址 : http://<本机IP>:{actual_port}")
    print(f"  USB 有线   : 网页内「手机连接」一键开启转发后手机填 {local_url}")
    print(f"  推理设备   : {dev_label}")
    print(f"  模型目录   : {opts['model_dir']}")
    print(f"  配置文件   : {opts['config_path']}")
    print("  隐私承诺   : 100% 本地离线 ONNX · 零云端上传 · 零媒体留存")
    if opts["port_shifted"]:
        print(f"  [提示] 默认端口 {DEFAULT_PORT} 已被占用，已自动切换至 {actual_port}")
    if not opts["ort_installed"]:
        print("  [提示] 当前 Python 未安装 onnxruntime，仅以控制台模式运行。")
        print("         NVIDIA 显卡请安装: pip install onnxruntime-gpu pillow numpy")
        print("         CPU 环境请安装   : pip install onnxruntime pillow numpy")
    print()
    print("  所有后续操作均可在浏览器控制台可视化完成。按 Ctrl+C 停止服务。")
    print()


def main(argv: Sequence[str] | None = None) -> int:
    _configure_windows_console_utf8()
    _register_cuda_dll_directories()
    has_ffmpeg = _ensure_ffmpeg_on_path()

    parser = _build_parser()
    args = parser.parse_args(list(argv) if argv is not None else None)

    logging.basicConfig(
        level=getattr(logging, args.log_level),
        format="%(asctime)s %(levelname)s %(name)s: %(message)s",
    )
    if not has_ffmpeg:
        logging.getLogger("localalbum").warning(
            "未检测到 ffmpeg/ffprobe，图片扫描可正常进行，视频深度分析将跳过。"
        )

    from localalbum_scanner.cli import build_serve_server
    from localalbum_scanner.logging_guard import install_privacy_log_filter
    from localalbum_scanner.web_app import _detect_lan_ipv4_addresses
    from localalbum_scanner.workspace import sweep_orphaned_session_workspaces

    install_privacy_log_filter()
    sweep_orphaned_session_workspaces()

    opts = resolve_launch_options(args)
    model_dir: Path = opts["model_dir"]
    auto_load = model_dir.is_dir() and opts["ort_installed"]

    stop_once = threading.Event()

    def _handle_web_shutdown() -> None:
        if stop_once.is_set():
            return
        print("\n  收到网页端关闭服务请求，正在安全停止 LocalAlbum 电脑伴侣并清理临时工作区…", flush=True)
        stop_once.set()

    server = build_serve_server(
        host=opts["host"],
        port=opts["port"],
        device=opts["device"],
        config_path=opts["config_path"],
        static_dir=opts["static_dir"],
        model_dir=model_dir if model_dir.is_dir() else None,
        tag_translations_csv=opts["tag_csv"],
        auto_load_models=auto_load,
        on_shutdown_request=_handle_web_shutdown,
    )

    server.start()
    actual_port = int(getattr(server, "port", opts["port"]) or opts["port"])
    lan_ips = _detect_lan_ipv4_addresses()
    lan_urls = [f"http://{ip}:{actual_port}" for ip in lan_ips]
    _print_banner(opts, lan_urls, actual_port)
    sys.stdout.flush()

    if not args.no_browser and _can_open_browser():
        url = f"http://127.0.0.1:{actual_port}"

        def _open_later() -> None:
            try:
                webbrowser.open(url, new=2)
            except Exception:
                pass

        timer = threading.Timer(0.4, _open_later)
        timer.daemon = True
        timer.start()

    def _handle_signal(_signum: int, _frame: Any) -> None:
        if stop_once.is_set():
            return
        print("\n  正在安全停止 LocalAlbum 电脑伴侣并清理临时工作区…", flush=True)
        stop_once.set()

    for sig_name in ("SIGINT", "SIGTERM", "SIGBREAK"):
        sig = getattr(signal, sig_name, None)
        if sig is not None:
            try:
                signal.signal(sig, _handle_signal)
            except Exception:
                pass

    try:
        while not stop_once.is_set():
            stop_once.wait(timeout=0.5)
    except KeyboardInterrupt:
        print("\n  已停止 LocalAlbum 电脑伴侣。", flush=True)
    finally:
        _arm_hard_exit_watchdog(10.0, exit_code=0)
        server.stop()
        for stream in (sys.stdout, sys.stderr):
            try:
                stream.flush()
            except Exception:
                pass
        logging.shutdown()
        _arm_hard_exit_watchdog(2.0, exit_code=0)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
