from __future__ import annotations

import io
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import pytest
from PIL import Image

from localalbum_scanner.cli import run_scan_command
from localalbum_scanner.lan_server import LanServerConfig, LanUpgradeService
from localalbum_scanner.pipeline import (
    BatchConfig,
    PipelineBackends,
    SemanticResult,
    get_semantic_space,
)
from localalbum_scanner.rate_tracker import SlidingRateTracker, format_rate_value
from localalbum_scanner.video_pipeline import PreparedVideoInputs, VideoAnalysisResult, VideoProbeInfo
from localalbum_scanner.web_app import WebConsoleConfig, WebConsoleService


@dataclass
class _FakeSemanticBackend:
    provider_id: str = "imported:semantic:test-clip"
    model_id: str = "test-clip-b32"
    model_version: int = 2
    embedding_dim: int = 8

    def embed_images(self, image_paths: list[Path]) -> list[SemanticResult]:
        space = get_semantic_space(self)
        return [
            SemanticResult(
                vector=[0.1] * self.embedding_dim,
                space_id=space.space_id,
                codec_id=space.codec_id,
                format_version=space.format_version,
                model_version=space.model_version,
            )
            for _ in image_paths
        ]


def _make_png_bytes(size: tuple[int, int] = (32, 32), color: tuple[int, int, int] = (40, 120, 200)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", size, color).save(buf, format="PNG")
    return buf.getvalue()


def test_sliding_rate_tracker_warmup_shift_stall_and_reset() -> None:
    tracker = SlidingRateTracker()
    tracker.reset(0, 0)

    # Cold warmup: 1 item takes 10s, then steady 2 items/sec from t=10s..20s
    tracker.record(10_000, 1)
    tracker.record(12_000, 5)
    tracker.record(14_000, 9)
    tracker.record(16_000, 13)
    tracker.record(18_000, 17)
    assert tracker.rate(18_000) == pytest.approx(2.0, abs=0.05)

    # Sliding window regime shift: slows down to 0.5 items/sec for >90s
    t = 18_000
    cnt = 17
    for _ in range(25):
        t += 4_000
        cnt += 2
        tracker.record(t, cnt)
    assert tracker.rate(t) == pytest.approx(0.5, abs=0.05)

    # Inter-batch polling within grace window stays flat (no sawtooth drop)
    r_at_sample = tracker.rate(t, running=True)
    assert tracker.rate(t + 4_000, running=True) == pytest.approx(r_at_sample, rel=1e-6)

    # Stall beyond grace window smoothly decays rate downward
    r_stalled = tracker.rate(t + 40_000, running=True)
    assert 0.0 < r_stalled < r_at_sample

    # Very slow (>90s per item) keeps 2-point anchor rather than returning 0
    slow = SlidingRateTracker()
    slow.reset(0, 0)
    slow.record(110_000, 1)
    slow.record(220_000, 2)
    slow.record(330_000, 3)
    assert slow.rate(330_000) == pytest.approx(1.0 / 110.0, abs=0.002)
    assert format_rate_value(slow.rate(330_000)) == pytest.approx(0.009, abs=0.001)

    # Counter decrease (e.g. new library) resets cleanly
    slow.record(335_000, 1)
    assert len(slow._samples) == 0


def test_web_console_incremental_video_eta_regression() -> None:
    clock = [1_000_000]

    def now_ms() -> int:
        return clock[0]

    def runner(_req: dict[str, Any], update_cb: Any) -> dict[str, Any]:
        # Simulate video stage starting at t=1_000_000ms (with 5985 skipped, 4599 to run)
        clock[0] += 1_000
        update_cb(
            0.65,
            44_701,
            55_285,
            "video",
            {
                "phaseLabel": "准备分析视频 0/4599",
                "videoTotal": 10_584,
                "videoTargetTotal": 4_599,
                "videoSkipped": 5_985,
                "videoProcessed": 0,
                "videoFailed": 0,
            },
        )
        # Process 402 videos and 49 failures across 268 seconds (~1.68 items/sec total, ~1.50 ok/sec)
        for i in range(1, 10):
            clock[0] += 26_800
            update_cb(
                0.70,
                44_701 + i * 40,
                55_285,
                "video",
                {
                    "phaseLabel": f"视频分析 {i * 40}/4599",
                    "videoTotal": 10_584,
                    "videoTargetTotal": 4_599,
                    "videoSkipped": 5_985,
                    "videoProcessed": int(round(402 * (i / 10.0))),
                    "videoFailed": int(round(49 * (i / 10.0))),
                },
            )
        clock[0] += 26_800
        update_cb(
            0.72,
            44_701 + 402,
            55_285,
            "video",
            {
                "phaseLabel": "视频分析 402/4599",
                "videoTotal": 10_584,
                "videoTargetTotal": 4_599,
                "videoSkipped": 5_985,
                "videoProcessed": 402,
                "videoFailed": 49,
            },
        )
        return {"processedCount": 45_103, "totalCount": 55_285}

    # Test live via manual progress calls before runner finishes
    svc = WebConsoleService(WebConsoleConfig(run_scans_inline=False), now_ms_fn=now_ms)
    svc._progress.running = True
    svc._progress.status = "running"
    svc._progress.started_at_ms = clock[0]

    svc._update_progress(
        0.65,
        44_701,
        55_285,
        "video",
        {
            "videoTotal": 10_584,
            "videoTargetTotal": 4_599,
            "videoSkipped": 5_985,
            "videoProcessed": 0,
            "videoFailed": 0,
        },
    )
    # 10 steps at exact 1.50 processed+failed / s -> 201 processed + 24 failed over 150s, then 402+49 at 300s
    for step in range(1, 11):
        clock[0] += 30_000
        proc = round(402 * step / 10.0)
        fail = round(49 * step / 10.0)
        svc._update_progress(
            0.70,
            44_701 + proc,
            55_285,
            "video",
            {
                "videoTotal": 10_584,
                "videoTargetTotal": 4_599,
                "videoSkipped": 5_985,
                "videoProcessed": proc,
                "videoFailed": fail,
            },
        )

    snap = svc.get_progress()
    assert snap["rateUnit"] == "video"
    assert snap["etaScope"] == "scan"
    assert snap["videoTargetTotal"] == 4_599
    assert snap["videoSkipped"] == 5_985
    # 451 total handled / 300s ≈ 1.50/s; remaining = 4599 - 402 - 49 = 4148 -> ~2765s (NOT ~9935s)
    assert snap["itemsPerSecond"] == pytest.approx(1.50, abs=0.05)
    assert snap["etaSeconds"] == pytest.approx(4148 / snap["itemsPerSecond"], rel=0.05)
    assert snap["etaSeconds"] < 3000

    # Also verify legacy caller omitting videoTargetTotal falls back to stages["video"]["total"]
    svc._progress.video_target_total = None
    svc._progress.stages = [{"id": "video", "total": 4_599, "completed": 402}]
    snap_legacy = svc.get_progress()
    assert snap_legacy["etaSeconds"] == pytest.approx(4148 / snap_legacy["itemsPerSecond"], rel=0.05)


def test_web_console_image_stage_oscillation_does_not_reset_timer() -> None:
    clock = [50_000]
    svc = WebConsoleService(now_ms_fn=lambda: clock[0])
    svc._progress.running = True
    svc._progress.status = "running"
    svc._progress.started_at_ms = clock[0]

    # Enter image phase
    svc._update_progress(
        0.2,
        0,
        100,
        "core:semantic",
        {"imageTotal": 100, "imageTargetTotal": 100, "imageProcessed": 0, "imageActualProcessed": 0},
    )
    anchor = svc._progress.stage_started_at_ms
    assert anchor == 50_000

    # Simulate 5 batches oscillating across core:* sub-stages -> images
    for b in range(1, 6):
        for sub in ("core:semantic", "core:scene", "core:face", "core:ocr"):
            clock[0] += 500
            svc._update_progress(
                0.2 + b * 0.05,
                (b - 1) * 20,
                100,
                sub,
                {
                    "imageTotal": 100,
                    "imageTargetTotal": 100,
                    "imageProcessed": (b - 1) * 20,
                    "imageActualProcessed": (b - 1) * 20,
                },
            )
            assert svc._progress.stage_started_at_ms == anchor
        clock[0] += 500
        svc._update_progress(
            0.2 + b * 0.05,
            b * 20,
            100,
            "images",
            {
                "imageTotal": 100,
                "imageTargetTotal": 100,
                "imageProcessed": b * 20,
                "imageActualProcessed": b * 20,
            },
        )
        assert svc._progress.stage_started_at_ms == anchor

    snap = svc.get_progress()
    # 5 batches * (5 * 0.5s = 2.5s/batch) = 12.5s for 100 images -> 8.0 img/s (never spikes to 40+)
    assert snap["rateUnit"] == "image"
    assert snap["itemsPerSecond"] == pytest.approx(8.0, abs=0.5)
    assert snap["etaSeconds"] is None  # 100/100 done -> remaining is 0


def test_web_console_skipped_images_and_stage_scope() -> None:
    clock = [100_000]
    svc = WebConsoleService(now_ms_fn=lambda: clock[0])
    svc._progress.running = True
    svc._progress.status = "running"
    svc._progress.started_at_ms = clock[0]

    # Fast cached/skipped batches of 40,000 images over 2s must not report inflated speed
    svc._update_progress(
        0.2,
        0,
        45_000,
        "images",
        {
            "imageTotal": 41_000,
            "imageTargetTotal": 1_000,
            "imageProcessed": 20_000,
            "imageActualProcessed": 0,
            "imageSkipped": 20_000,
            "videoTotal": 4_000,
            "videoTargetTotal": 500,
        },
    )
    clock[0] += 2_000
    svc._update_progress(
        0.4,
        40_000,
        45_000,
        "images",
        {
            "imageTotal": 41_000,
            "imageTargetTotal": 1_000,
            "imageProcessed": 40_000,
            "imageActualProcessed": 0,
            "imageSkipped": 40_000,
            "videoTotal": 4_000,
            "videoTargetTotal": 500,
        },
    )
    snap_skip = svc.get_progress()
    assert snap_skip["itemsPerSecond"] == 0.0
    assert snap_skip["etaSeconds"] is None
    assert snap_skip["rateUnit"] == "image"

    # Now real AI processing starts: 100 actual images every 10s = 10.0 img/s
    for i in range(1, 5):
        clock[0] += 10_000
        svc._update_progress(
            0.45,
            40_000 + i * 100,
            45_000,
            "images",
            {
                "imageTotal": 41_000,
                "imageTargetTotal": 1_000,
                "imageProcessed": 40_000 + i * 100,
                "imageActualProcessed": i * 100,
                "imageSkipped": 40_000,
                "videoTotal": 4_000,
                "videoTargetTotal": 500,
            },
        )

    snap_real = svc.get_progress()
    assert snap_real["itemsPerSecond"] == pytest.approx(10.0, abs=0.2)
    # 1000 target - 400 done = 600 remaining at 10/s -> 60s, stage-scoped because 500 videos remain
    assert snap_real["etaSeconds"] == pytest.approx(60.0, abs=1.0)
    assert snap_real["etaScope"] == "stage"


def test_web_console_no_bogus_fallthrough_and_multilib_reset() -> None:
    clock = [10_000]
    svc = WebConsoleService(now_ms_fn=lambda: clock[0])
    svc._progress.running = True
    svc._progress.status = "running"
    svc._progress.started_at_ms = clock[0]

    # Discover and fingerprint must not synthesize ETAs from elapsed*(1-p)/p
    clock[0] += 2_000
    svc._update_progress(0.08, 0, 1000, "discover", {"phaseLabel": "发现 1000 项"})
    assert svc.get_progress()["etaSeconds"] is None
    assert svc.get_progress()["itemsPerSecond"] == 0.0

    clock[0] += 3_000
    svc._update_progress(0.15, 0, 1000, "fingerprint", {"phaseLabel": "指纹 500/1000"})
    assert svc.get_progress()["etaSeconds"] is None
    assert svc.get_progress()["itemsPerSecond"] == 0.0

    # Entering video before 1st video finishes must NOT fall back to processedCount (images) rate!
    clock[0] += 5_000
    svc._update_progress(
        0.65,
        800,
        1000,
        "video",
        {
            "imageTotal": 800,
            "imageProcessed": 800,
            "imageActualProcessed": 800,
            "videoTotal": 200,
            "videoTargetTotal": 200,
            "videoProcessed": 0,
            "currentLibraryIndex": 1,
            "totalLibraries": 2,
        },
    )
    snap_vid_entry = svc.get_progress()
    assert snap_vid_entry["itemsPerSecond"] == 0.0
    assert snap_vid_entry["etaSeconds"] is None
    assert snap_vid_entry["rateUnit"] == "video"

    # Publish while running must not synthesize ETA either
    clock[0] += 2_000
    svc._update_progress(0.93, 900, 1000, "publish", {"phaseLabel": "原子发布"})
    assert svc.get_progress()["etaSeconds"] is None

    # Switching to library 2 resets target counters & trackers without wiping lib 2's details
    clock[0] += 1_000
    svc._update_progress(
        0.70,
        10,
        50,
        "video",
        {
            "currentLibraryIndex": 2,
            "totalLibraries": 2,
            "videoTotal": 50,
            "videoTargetTotal": 20,
            "videoProcessed": 0,
        },
    )
    assert svc._progress.video_target_total == 20
    assert svc._progress.image_target_total is None

    clock[0] += 5_000
    svc._update_progress(
        0.75,
        15,
        50,
        "video",
        {
            "currentLibraryIndex": 2,
            "totalLibraries": 2,
            "videoTotal": 50,
            "videoTargetTotal": 20,
            "videoProcessed": 5,
        },
    )
    snap_lib2 = svc.get_progress()
    assert snap_lib2["itemsPerSecond"] == pytest.approx(1.0, abs=0.05)
    assert snap_lib2["etaSeconds"] == pytest.approx(15.0, abs=1.0)


def test_run_scan_command_emits_accurate_targets_and_skipped(
    tmp_path: Path, monkeypatch: pytest.MonkeyPatch
) -> None:
    lib_root = tmp_path / "lib"
    lib_root.mkdir()
    (lib_root / "img1.png").write_bytes(_make_png_bytes((24, 24), (10, 20, 30)))
    (lib_root / "img2.png").write_bytes(_make_png_bytes((24, 24), (40, 50, 60)))
    (lib_root / "vid1.mp4").write_bytes(b"fake-mp4-1")
    (lib_root / "vid2.mp4").write_bytes(b"fake-mp4-2")

    monkeypatch.setattr(
        "localalbum_scanner.cli._probe_video_metadata",
        lambda _p, _b: {"durationMs": 2000, "width": 64, "height": 64},
    )

    def fake_prepare(video_path: Path, work_root: Path, **_kw: Any) -> PreparedVideoInputs:
        wd = work_root / f"p_{video_path.stem}"
        wd.mkdir(parents=True, exist_ok=True)
        kf = wd / "kf0.jpg"
        Image.new("RGB", (32, 32), (80, 90, 100)).save(kf, format="JPEG")
        return PreparedVideoInputs(
            src_video=video_path,
            work_dir=wd,
            probe=VideoProbeInfo(duration_ms=2000, has_audio=False, width=32, height=32, fps=30.0),
            keyframes=[kf],
            sharpness_scores=[10.0],
        )

    def fake_analyze_batch(preps: list[PreparedVideoInputs], backends: Any, **kw: Any) -> list[VideoAnalysisResult]:
        _ = get_semantic_space(backends.semantic)
        return [
            VideoAnalysisResult(
                cover_frame_bytes_grid=b"grid",
                cover_frame_bytes_preview=b"prev",
                faces=[],
                segment_embeddings=[],
                asr_text="",
                ocr_text="",
                vlm_summary="",
                timeline_markers=[],
                ai_labels=["clip"],
                scene_type="indoor",
                media_domain="general",
                quality_score=0.8,
                fts_text="clip",
            )
            for _ in preps
        ]

    monkeypatch.setattr("localalbum_scanner.cli.prepare_video_inputs", fake_prepare)
    monkeypatch.setattr("localalbum_scanner.cli.analyze_prepared_videos_batch", fake_analyze_batch)

    backends = PipelineBackends(semantic=_FakeSemanticBackend())
    # Scan only once for img1 + vid1 first (add img2 + vid2 afterward)
    (lib_root / "img2.png").unlink()
    (lib_root / "vid2.mp4").unlink()
    run_scan_command(
        lib_root,
        mode="full",
        backends=backends,
        batch_config=BatchConfig(device="cpu", batch_size=2, ocr_batch_size=2),
        base_tmp=tmp_path / "ws1",
    )

    # Add 1 new image + 1 new video, then incremental scan
    (lib_root / "img2.png").write_bytes(_make_png_bytes((24, 24), (40, 50, 60)))
    (lib_root / "vid2.mp4").write_bytes(b"fake-mp4-2")
    emitted: list[tuple[str | None, dict[str, Any]]] = []

    def _capture(_frac: float, _proc: int, _total: int, stage: str | None, details: dict[str, Any]) -> None:
        emitted.append((stage, dict(details)))

    summary = run_scan_command(
        lib_root,
        mode="incremental",
        backends=backends,
        batch_config=BatchConfig(device="cpu", batch_size=2, ocr_batch_size=2),
        base_tmp=tmp_path / "ws2",
        detail_callback=_capture,
    )
    assert summary["processedCount"] == 3  # 2 image items iterated + 1 new video

    vid_emits = [d for st, d in emitted if st == "video"]
    assert len(vid_emits) >= 2
    # First emit must advertise target=1, skipped=1, processed=0
    assert vid_emits[0]["videoTotal"] == 2
    assert vid_emits[0]["videoTargetTotal"] == 1
    assert vid_emits[0]["videoSkipped"] == 1
    assert vid_emits[0]["videoProcessed"] == 0
    # Final image emit reports 1 actual processed, 1 skipped, 1 target
    img_emits = [d for st, d in emitted if st == "images"]
    assert img_emits[-1]["imageTargetTotal"] == 1
    assert img_emits[-1]["imageActualProcessed"] == 1
    assert img_emits[-1]["imageSkipped"] == 1


def test_lan_upgrade_companion_download_and_stage_transition_eta(tmp_path: Path) -> None:
    clock = [1_000_000]

    def fake_video_proc(video_path: Path, work_dir: Path, backends: Any, **kw: Any) -> VideoAnalysisResult:
        clock[0] += 1_000  # 1s per video
        return VideoAnalysisResult(
            cover_frame_bytes_grid=b"grid",
            cover_frame_bytes_preview=b"prev",
            faces=[],
            segment_embeddings=[],
            asr_text="",
            ocr_text="",
            vlm_summary="",
            timeline_markers=[],
            ai_labels=["vid"],
            scene_type="outdoor",
            media_domain="travel",
            quality_score=0.9,
            fts_text="vid",
        )

    svc = LanUpgradeService(
        LanServerConfig(base_tmp=tmp_path / "lan_ws"),
        backends=PipelineBackends(semantic=_FakeSemanticBackend()),
        now_ms_fn=lambda: clock[0],
        process_video_fn=fake_video_proc,
    )

    # Start session: 100 images + 20 videos
    svc.update_client_status(
        {
            "phase": "start",
            "deviceName": "TestPhone",
            "clientTotal": 120,
            "clientImagesTotal": 100,
            "clientVideosTotal": 20,
        }
    )

    # 60 seconds downloading text_package.zip
    clock[0] += 30_000
    s_sync = svc.update_client_status(
        {
            "phase": "sync_companion",
            "companionBytesRead": 250 * 1024 * 1024,
            "companionBytesTotal": 500 * 1024 * 1024,
        }
    )
    assert s_sync["itemsPerSecond"] == 0.0
    assert s_sync["etaSeconds"] is None

    clock[0] += 30_000

    # Process 10 images cleanly in 2 seconds (5.0 img/s)
    svc.update_client_status({"phase": "image"})
    img_bytes = _make_png_bytes()
    for idx in range(10):
        clock[0] += 200
        svc.upgrade_image(img_bytes, filename=f"p{idx}.png", media_key=f"{idx:032x}")

    snap_img = svc.get_activity_snapshot()
    assert snap_img["rateUnit"] == "image"
    # Image rate must NOT be dragged down by the 60s companion download (60s -> would be ~0.16/s)
    assert snap_img["itemsPerSecond"] == pytest.approx(5.0, abs=0.4)
    # Videos have not started yet -> ETA is stage-scoped for remaining 90 images (~18s)
    assert snap_img["etaScope"] == "stage"
    assert snap_img["etaSeconds"] == pytest.approx(90 / snap_img["itemsPerSecond"], rel=0.1)

    # Switch to video phase: process 2 videos + 1 failed video
    svc.update_client_status({"phase": "video", "clientImagesCompleted": 90, "clientFailed": 10})
    up1 = svc.upload_video_chunk(None, b"mp4", chunk_index=0, is_last=True, filename="a.mp4")
    svc.process_video_session(up1["sessionId"], media_key="a" * 32)
    up2 = svc.upload_video_chunk(None, b"mp4", chunk_index=0, is_last=True, filename="b.mp4")
    svc.process_video_session(up2["sessionId"], media_key="b" * 32)
    with svc._lock:
        svc._activity["videosFailed"] += 1
        fail_ms = clock[0] + 1_000
        clock[0] = fail_ms
        svc._activity["_vidRate"].record(fail_ms, 3)

    snap_vid = svc.get_activity_snapshot()
    assert snap_vid["rateUnit"] == "video"
    assert snap_vid["etaScope"] == "scan"
    assert snap_vid["itemsPerSecond"] == pytest.approx(1.0, abs=0.2)
    # Remaining videos: 20 - 2 completed - 1 failed = 17
    assert snap_vid["etaSeconds"] == pytest.approx(17 / snap_vid["itemsPerSecond"], rel=0.1)
