from __future__ import annotations

import io
import json
import math
import subprocess
import wave
from dataclasses import dataclass
from pathlib import Path

import numpy as np
from PIL import Image, ImageDraw
import pytest

from localalbum_scanner.pipeline import (
    CODEC_FLOAT32_LE,
    FaceDetection,
    OcrResult,
    PipelineBackends,
    QualityResult,
    SceneResult,
    SemanticResult,
    VlmCaptionClient,
    compute_space_id,
)
from localalbum_scanner.protocol import compute_face_key
from localalbum_scanner.video_pipeline import (
    TIMELINE_MARKERS_PLUGIN_ID,
    AsrResult,
    AsrSegment,
    ExtractedKeyframe,
    VideoProbeInfo,
    process_video,
)


# ---------------------------------------------------------------------------
# Helpers & Fakes
# ---------------------------------------------------------------------------


def _generate_synthetic_video(
    out_path: Path,
    *,
    with_audio: bool,
    duration_s: float = 2.0,
) -> Path:
    cmd = [
        "ffmpeg",
        "-y",
        "-f",
        "lavfi",
        "-i",
        f"testsrc=duration={duration_s}:size=320x240:rate=10",
    ]
    if with_audio:
        cmd.extend(["-f", "lavfi", "-i", f"sine=frequency=440:duration={duration_s}"])
    cmd.extend(["-c:v", "libx264", "-pix_fmt", "yuv420p"])
    if with_audio:
        cmd.extend(["-c:a", "aac", "-shortest"])
    cmd.append(str(out_path))
    subprocess.run(cmd, check=True, capture_output=True)
    return out_path


def _unit_vec(dim: int, angle_rad: float) -> list[float]:
    v = [0.0] * dim
    v[0] = math.cos(angle_rad)
    v[1] = math.sin(angle_rad)
    return v


@dataclass
class FakeVideoSemanticBackend:
    provider_id: str = "imported:semantic:siglip2_base"
    model_id: str = "siglip2-base"
    model_version: int = 1
    embedding_dim: int = 16
    codec_id: str = CODEC_FLOAT32_LE

    @property
    def space_id(self) -> str:
        return compute_space_id(
            self.provider_id,
            self.model_id,
            self.model_version,
            self.embedding_dim,
            self.codec_id,
        )

    def embed_images(self, image_paths: list[Path]) -> list[SemanticResult]:
        out: list[SemanticResult] = []
        for idx, _ in enumerate(image_paths):
            vec = [0.0] * self.embedding_dim
            vec[idx % self.embedding_dim] = 1.0
            out.append(
                SemanticResult(
                    vector=vec,
                    space_id=self.space_id,
                    codec_id=self.codec_id,
                    model_version=self.model_version,
                )
            )
        return out


@dataclass
class FakeVideoFaceBackend:
    provider_id: str = "pc:face:insightface"
    model_id: str = "buffalo_l"
    model_version: int = 1

    def detect_faces(self, image_paths: list[Path]) -> list[list[FaceDetection]]:
        # Frame 0 & Frame 1 have same person (cos = cos(0.2) ~= 0.98 >= 0.65);
        # Frame 1 also has a distinct second person (cos(pi/2) = 0.0 < 0.65).
        person_a_frame0 = _unit_vec(512, 0.0)
        person_a_frame1 = _unit_vec(512, 0.2)
        person_b_frame1 = _unit_vec(512, math.pi / 2.0)

        results: list[list[FaceDetection]] = []
        for idx, _ in enumerate(image_paths):
            if idx == 0:
                results.append(
                    [FaceDetection(box_norm=(0.1, 0.1, 0.4, 0.5), embedding=person_a_frame0, confidence=0.85)]
                )
            elif idx == 1:
                results.append(
                    [
                        FaceDetection(box_norm=(0.12, 0.12, 0.44, 0.54), embedding=person_a_frame1, confidence=0.97),
                        FaceDetection(box_norm=(0.6, 0.2, 0.85, 0.6), embedding=person_b_frame1, confidence=0.91),
                    ]
                )
            else:
                results.append(
                    [FaceDetection(box_norm=(0.11, 0.11, 0.41, 0.51), embedding=person_a_frame0, confidence=0.80)]
                )
        return results


@dataclass
class FakeVideoOcrBackend:
    provider_id: str = "pc:ocr:ppocrv5"
    model_id: str = "ppocrv5"
    model_version: int = 1

    def recognize_text(self, image_paths: list[Path]) -> list[OcrResult]:
        return [
            OcrResult(text="BOARDING GATE A12" if idx == 0 else "")
            for idx, _ in enumerate(image_paths)
        ]


@dataclass
class FakeVideoSceneBackend:
    provider_id: str = "pc:scene:eva02"
    model_id: str = "eva02"
    model_version: int = 1

    def classify_scenes(self, image_paths: list[Path]) -> list[SceneResult]:
        return [SceneResult(scene_type="airport", media_domain="travel", labels=["terminal"]) for _ in image_paths]


@dataclass
class FakeVideoQualityBackend:
    provider_id: str = "pc:quality:musiq"
    model_id: str = "musiq"
    model_version: int = 1

    def score_quality(self, image_paths: list[Path]) -> list[QualityResult]:
        return [QualityResult(score=0.85) for _ in image_paths]


class FakeAsrBackend:
    provider_id = "pc:asr:faster_whisper"
    model_id = "whisper-small"
    model_version = 1

    def __init__(self) -> None:
        self.called = False
        self.observed_channels = 0
        self.observed_rate = 0

    def transcribe(self, audio_wav_path: Path) -> AsrResult:
        self.called = True
        with wave.open(str(audio_wav_path), "rb") as wf:
            self.observed_channels = wf.getnchannels()
            self.observed_rate = wf.getframerate()
        return AsrResult(
            text="Flight boarding now at gate twelve.",
            segments=[AsrSegment(start_ms=400, end_ms=1800, text="Flight boarding now at gate twelve.")],
        )


def _make_fake_vlm() -> VlmCaptionClient:
    def _req(url: str, headers: dict[str, str], payload: dict[str, object], timeout: float) -> dict[str, object]:
        return {
            "choices": [
                {
                    "message": {
                        "content": json.dumps(
                            {
                                "aiLabels": ["departure", "signage"],
                                "sceneType": "airport",
                                "mediaDomain": "travel",
                                "vlmSummary": "Passengers walking near departure gate signage.",
                            }
                        )
                    }
                }
            ]
        }

    return VlmCaptionClient("http://127.0.0.1:8000", request_fn=_req)


# ---------------------------------------------------------------------------
# Tests
# ---------------------------------------------------------------------------


def test_silent_video_skips_asr_cleanly_and_produces_full_visual_artifacts(tmp_path: Path) -> None:
    video_path = _generate_synthetic_video(tmp_path / "silent.mp4", with_audio=False, duration_s=2.0)
    workspace = tmp_path / "ws"
    asr = FakeAsrBackend()
    media_key = "1" * 64

    backends = PipelineBackends(
        semantic=FakeVideoSemanticBackend(),
        scene=FakeVideoSceneBackend(),
        face=FakeVideoFaceBackend(),
        ocr=FakeVideoOcrBackend(),
        quality=FakeVideoQualityBackend(),
        vlm=_make_fake_vlm(),
        asr=asr,
    )

    result = process_video(
        video_path,
        workspace,
        backends,
        media_key=media_key,
        interval_seconds=1.0,
    )

    # Silent video: ASR skipped gracefully without failing visual/OCR/VLM/face stages
    assert result.has_audio is False
    assert asr.called is False
    assert result.asr_text == ""

    # Cover thumbnails: valid 256x256 grid WebP and aspect-preserving preview WebP (320x240, not upscaled)
    with Image.open(io.BytesIO(result.cover_frame_bytes_grid)) as g_im:
        assert g_im.format == "WEBP"
        assert g_im.size == (256, 256)
    with Image.open(io.BytesIO(result.cover_frame_bytes_preview)) as p_im:
        assert p_im.format == "WEBP"
        assert p_im.size == (320, 240)

    # Intra-video face dedup: 2 unique people (person A merged across frames, person B distinct)
    assert len(result.faces) == 2
    assert result.faces[0].face_key == compute_face_key(media_key, result.faces[0].box_norm)
    assert result.faces[1].face_key == compute_face_key(media_key, result.faces[1].box_norm)

    # Segmented embeddings monotonic and bounded
    assert len(result.segment_embeddings) >= 2
    for idx, seg in enumerate(result.segment_embeddings):
        assert seg.segment_index == idx
        assert 0 <= seg.start_ms <= seg.end_ms
        assert seg.sync_tier == "PC_HIGH"
        assert seg.space_id.startswith("sem:")

    # OCR, VLM, FTS text, and feature_store timeline markers
    assert "BOARDING GATE A12" in result.ocr_text
    assert "Passengers walking" in result.vlm_summary
    assert "BOARDING GATE A12" in result.fts_text
    assert "Passengers walking" in result.fts_text

    fs_entry = result.to_feature_store_dict("ext://lib-1/silent.mp4")
    assert fs_entry["pluginId"] == TIMELINE_MARKERS_PLUGIN_ID
    assert fs_entry["featureType"] == "timeline_markers"
    markers_json = json.loads(fs_entry["dataJson"])
    kinds = {m["kind"] for m in markers_json}
    assert {"face", "ocr", "vlm"}.issubset(kinds)
    assert "asr" not in kinds
    assert all("timestampMs" in m and "label" in m for m in markers_json)

    # Zero leftover work dirs inside workspace
    assert list(workspace.iterdir()) == []


def test_video_with_audio_extracts_16khz_mono_wav_and_emits_asr_markers(tmp_path: Path) -> None:
    video_path = _generate_synthetic_video(tmp_path / "with_audio.mp4", with_audio=True, duration_s=2.0)
    workspace = tmp_path / "ws"
    asr = FakeAsrBackend()
    media_key = "2" * 64

    backends = PipelineBackends(
        semantic=FakeVideoSemanticBackend(),
        face=FakeVideoFaceBackend(),
        ocr=FakeVideoOcrBackend(),
        vlm=_make_fake_vlm(),
        asr=asr,
    )

    result = process_video(
        video_path,
        workspace,
        backends,
        media_key=media_key,
        interval_seconds=1.0,
    )

    assert result.has_audio is True
    assert asr.called is True
    assert asr.observed_channels == 1
    assert asr.observed_rate == 16000
    assert "Flight boarding now at gate twelve." in result.asr_text
    assert "Flight boarding now at gate twelve." in result.fts_text

    markers = json.loads(result.to_feature_store_dict()["dataJson"])
    kinds = {m["kind"] for m in markers}
    assert kinds == {"face", "asr", "ocr", "vlm"}
    asr_markers = [m for m in markers if m["kind"] == "asr"]
    assert asr_markers[0]["timestampMs"] == 400
    assert list(workspace.iterdir()) == []


def test_corrupt_and_zero_byte_frames_skipped_and_sharp_cover_selected(tmp_path: Path) -> None:
    dummy_video = tmp_path / "video.mp4"
    dummy_video.write_bytes(b"fake-video-container")
    workspace = tmp_path / "ws"

    def fake_probe(_: Path) -> VideoProbeInfo:
        return VideoProbeInfo(duration_ms=3000, has_audio=False, width=400, height=300, fps=30.0)

    def fake_extract(_: Path, frames_dir: Path, __: VideoProbeInfo) -> list[ExtractedKeyframe]:
        frames_dir.mkdir(parents=True, exist_ok=True)
        # 1. Zero-byte frame (must be skipped)
        zero_frame = frames_dir / "kf_00001.jpg"
        zero_frame.write_bytes(b"")
        # 2. Corrupt frame (must be skipped)
        corrupt_frame = frames_dir / "kf_00002.jpg"
        corrupt_frame.write_bytes(b"NOT_A_REAL_JPEG_BYTES")
        # 3. Blurry solid-color frame (low Laplacian variance)
        blurry_frame = frames_dir / "kf_00003.jpg"
        Image.new("RGB", (400, 300), (120, 120, 120)).save(blurry_frame, format="JPEG")
        # 4. Sharp high-contrast patterned frame (high Laplacian variance -> should win cover!)
        sharp_frame = frames_dir / "kf_00004.jpg"
        sharp_img = Image.new("RGB", (400, 300), (10, 10, 10))
        draw = ImageDraw.Draw(sharp_img)
        for x in range(0, 400, 8):
            draw.rectangle([x, 0, x + 3, 300], fill=(240, 240, 240))
        sharp_img.save(sharp_frame, format="JPEG", quality=95)

        return [
            ExtractedKeyframe(path=zero_frame, timestamp_ms=0, frame_index=0),
            ExtractedKeyframe(path=corrupt_frame, timestamp_ms=500, frame_index=1),
            ExtractedKeyframe(path=blurry_frame, timestamp_ms=1000, frame_index=2),
            ExtractedKeyframe(path=sharp_frame, timestamp_ms=2000, frame_index=3),
        ]

    backends = PipelineBackends(semantic=FakeVideoSemanticBackend())
    result = process_video(
        dummy_video,
        workspace,
        backends,
        probe_fn=fake_probe,
        extract_keyframes_fn=fake_extract,
    )

    # Only the 2 valid frames survived
    assert result.sampled_timestamps_ms == [1000, 2000]
    assert len(result.segment_embeddings) == 2
    assert result.segment_embeddings[0].start_ms == 1000
    assert result.segment_embeddings[0].end_ms == 2000
    assert result.segment_embeddings[1].start_ms == 2000
    assert result.segment_embeddings[1].end_ms == 3000

    # Verify the selected cover is the sharp striped frame (high luminance variance), not flat gray
    with Image.open(io.BytesIO(result.cover_frame_bytes_preview)) as cover:
        arr = np.asarray(cover.convert("L"), dtype=np.float32)
        assert float(np.std(arr)) > 40.0

    # Verify stateless to_dict() JSON serializability (used by LAN upgrade server)
    payload = result.to_dict()
    encoded = json.dumps(payload, ensure_ascii=False)
    decoded = json.loads(encoded)
    assert len(decoded["segmentEmbeddings"]) == 2
    assert decoded["featureStore"][0]["pluginId"] == TIMELINE_MARKERS_PLUGIN_ID

    assert list(workspace.iterdir()) == []


def test_video_sq8_ocr_modes_subprocess_kwargs_and_split_prepare_analyze(
    tmp_path: Path,
) -> None:
    from localalbum_scanner.pipeline import CODEC_SQ8_V1, OcrResult, ScanTuningConfig
    from localalbum_scanner.video_pipeline import (
        VideoSegmentEmbedding,
        _subprocess_kwargs,
        analyze_prepared_video,
        prepare_video_inputs,
    )

    skw = _subprocess_kwargs()
    assert skw["encoding"] == "utf-8"
    assert skw["errors"] == "replace"

    seg = VideoSegmentEmbedding(
        segment_index=0,
        start_ms=0,
        end_ms=1000,
        space_id="sem:test",
        embedding_blob=b"raw",
        dimension=4,
        vector=[0.1, 0.2, 0.3, 0.4],
    )
    seg_dict = seg.to_dict(codec_id=CODEC_SQ8_V1, include_vector=False)
    assert seg_dict["codecId"] == CODEC_SQ8_V1
    assert "vector" not in seg_dict

    dummy_video = tmp_path / "clip2.mp4"
    dummy_video.write_bytes(b"fake")
    ws = tmp_path / "ws"
    ws.mkdir()

    def fake_probe(_p: Path) -> VideoProbeInfo:
        return VideoProbeInfo(duration_ms=4000, has_audio=False, width=320, height=240, fps=30.0)

    def fake_extract(_v: Path, frames_dir: Path, _pr: VideoProbeInfo) -> list[ExtractedKeyframe]:
        frames_dir.mkdir(parents=True, exist_ok=True)
        out: list[ExtractedKeyframe] = []
        for idx in range(6):
            fp = frames_dir / f"kf_{idx}.jpg"
            Image.new("RGB", (160, 120), (idx * 35, 90, 140)).save(fp, format="JPEG")
            out.append(ExtractedKeyframe(path=fp, timestamp_ms=idx * 600, frame_index=idx))
        return out

    ocr_calls: list[int] = []

    class _CountingOcr:
        provider_id = "local:ocr"
        model_id = "ppocr"
        model_version = 1

        def recognize_text(self, image_paths: Sequence[Path]) -> list[OcrResult]:
            ocr_calls.append(len(image_paths))
            return [OcrResult(text=f"txt_{i}") for i in range(len(image_paths))]

    backends = PipelineBackends(semantic=FakeVideoSemanticBackend(), ocr=_CountingOcr())

    # video_ocr_mode = off -> 0 OCR calls & SQ8 segment embeddings
    prep_off = prepare_video_inputs(
        dummy_video,
        ws,
        tuning=ScanTuningConfig.from_preset("fast"),
        need_audio=False,
        probe_fn=fake_probe,
        extract_keyframes_fn=fake_extract,
    )
    res_off = analyze_prepared_video(
        prep_off,
        backends,
        tuning=ScanTuningConfig.from_preset("fast"),
    )
    assert ocr_calls == []
    assert res_off.segment_embeddings[0].codec_id == CODEC_SQ8_V1
    assert res_off.segment_embeddings[0].vector is None

    # video_ocr_mode = sampled -> <= 4 frames sent to OCR
    prep_sampled = prepare_video_inputs(
        dummy_video,
        ws,
        tuning=ScanTuningConfig.from_preset("balanced"),
        need_audio=False,
        probe_fn=fake_probe,
        extract_keyframes_fn=fake_extract,
    )
    analyze_prepared_video(
        prep_sampled,
        backends,
        tuning=ScanTuningConfig.from_preset("balanced"),
    )
    assert sum(ocr_calls) == 4
    assert list(ws.iterdir()) == []


def test_micro_batch_video_pipeline_pre_asr_and_adaptive_nokey(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from typing import Sequence
    from localalbum_scanner.pipeline import BatchConfig, ScanTuningConfig
    from localalbum_scanner.video_pipeline import (
        analyze_prepared_video,
        analyze_prepared_videos_batch,
        extract_keyframes_ffmpeg,
        prepare_video_inputs,
    )

    ws = tmp_path / "ws"
    ws.mkdir()
    v1 = tmp_path / "v1.mp4"
    v2 = tmp_path / "v2.mp4"
    v1.write_bytes(b"fake1")
    v2.write_bytes(b"fake2")

    def fake_probe(_p: Path) -> VideoProbeInfo:
        return VideoProbeInfo(duration_ms=12_000, has_audio=True, width=320, height=240, fps=30.0)

    def fake_extract(v: Path, frames_dir: Path, _pr: VideoProbeInfo) -> list[ExtractedKeyframe]:
        frames_dir.mkdir(parents=True, exist_ok=True)
        out: list[ExtractedKeyframe] = []
        base_color = 40 if v.name == "v1.mp4" else 180
        for idx in range(3):
            fp = frames_dir / f"kf_{idx}.jpg"
            Image.new("RGB", (128, 96), (base_color + idx * 10, 90, 120)).save(fp, format="JPEG")
            out.append(ExtractedKeyframe(path=fp, timestamp_ms=idx * 2000, frame_index=idx))
        return out

    def fake_audio(v: Path, wav_target: Path) -> Path:
        wav_target.parent.mkdir(parents=True, exist_ok=True)
        wav_target.write_bytes(b"RIFF" + (b"1" if v.name == "v1.mp4" else b"2") * 60)
        return wav_target

    scene_batches: list[int] = []
    asr_calls: list[str] = []

    class _CountingScene:
        provider_id = "local:scene"
        model_id = "wd"
        model_version = 1

        def classify_scenes(self, image_paths: Sequence[Path]) -> list[SceneResult]:
            scene_batches.append(len(image_paths))
            return [
                SceneResult(scene_type="outdoor", media_domain="photo", labels=[f"tag_{i}"])
                for i in range(len(image_paths))
            ]

    class _CountingAsr:
        provider_id = "local:asr"
        model_id = "sv"
        model_version = 1

        def transcribe(self, audio_wav_path: Path) -> AsrResult:
            asr_calls.append(audio_wav_path.name)
            return AsrResult(
                text="hello world",
                segments=[AsrSegment(start_ms=0, end_ms=900, text="hello world")],
            )

    class _Sem:
        provider_id = "local:sem"
        model_id = "clip"
        model_version = 1
        embedding_dim = 4

        def embed_images(self, image_paths: Sequence[Path]) -> list[list[float]]:
            return [[0.5, 0.5, 0.5, 0.5] for _ in image_paths]

    asr = _CountingAsr()
    backends = PipelineBackends(semantic=_Sem(), scene=_CountingScene(), asr=asr)
    tuning = ScanTuningConfig.from_preset("balanced")

    p1 = prepare_video_inputs(
        v1,
        ws,
        tuning=tuning,
        asr_backend=asr,
        probe_fn=fake_probe,
        extract_keyframes_fn=fake_extract,
        extract_audio_fn=fake_audio,
    )
    p2 = prepare_video_inputs(
        v2,
        ws,
        tuning=tuning,
        asr_backend=asr,
        probe_fn=fake_probe,
        extract_keyframes_fn=fake_extract,
        extract_audio_fn=fake_audio,
    )
    assert len(asr_calls) == 2
    assert p1.asr_result is not None and p1.wav_path is None
    assert p2.asr_result is not None and p2.wav_path is None

    batch_res = analyze_prepared_videos_batch(
        [p1, p2],
        backends,
        media_keys=["mk1", "mk2"],
        batch_config=BatchConfig(device="cuda", batch_size=32, ocr_batch_size=16),
        tuning=tuning,
    )
    assert len(batch_res) == 2
    assert scene_batches == [2]  # batched, NOT [1, 1]
    assert len(asr_calls) == 2   # NOT re-invoked in analyze phase
    assert batch_res[0].asr_text == "hello world"
    assert batch_res[1].ai_labels == ["tag_1"]
    assert list(ws.iterdir()) == []

    # Compare against single-video path equivalence
    p_single = prepare_video_inputs(
        v1,
        ws,
        tuning=tuning,
        asr_backend=asr,
        probe_fn=fake_probe,
        extract_keyframes_fn=fake_extract,
        extract_audio_fn=fake_audio,
    )
    single_res = analyze_prepared_video(
        p_single,
        backends,
        media_key="mk1",
        batch_config=BatchConfig(device="cuda", batch_size=32, ocr_batch_size=16),
        tuning=tuning,
    )
    assert single_res.asr_text == batch_res[0].asr_text
    assert len(single_res.segment_embeddings) == len(batch_res[0].segment_embeddings)
    assert list(ws.iterdir()) == []

    # Adaptive mode at 12_000 ms (>= 10s threshold) must use -skip_frame:v nokey
    seen_cmds: list[list[str]] = []

    def fake_run(cmd: list[str], **_kw: object) -> subprocess.CompletedProcess[str]:
        seen_cmds.append(list(cmd))
        out_dir = Path(cmd[-1]).parent if cmd[-1].endswith(".wav") else Path(cmd[-1]).parent
        for item in cmd:
            if item.endswith("kf_%05d.jpg"):
                p = Path(item.replace("%05d", "00001"))
                p.parent.mkdir(parents=True, exist_ok=True)
                Image.new("RGB", (64, 64), (10, 20, 30)).save(p, format="JPEG")
        return subprocess.CompletedProcess(cmd, 0, "", "[Parsed_showinfo] pts_time:0.500")

    monkeypatch.setattr("localalbum_scanner.video_pipeline.subprocess.run", fake_run)
    kfs = extract_keyframes_ffmpeg(
        v1,
        tmp_path / "kf_12s",
        VideoProbeInfo(duration_ms=12_000, has_audio=False, width=320, height=240, fps=30.0),
        frame_mode="adaptive",
        hwaccel="none",
    )
    assert len(kfs) == 1
    assert any("-skip_frame:v" in c and "nokey" in c for c in seen_cmds)


def test_ffmpeg_ycgco_colorspace_and_damaged_audio_recovery(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from localalbum_scanner.video_pipeline import (
        _run_ffmpeg_frame_select,
        extract_keyframes_ffmpeg,
        probe_video_ffprobe,
    )

    dummy_v = tmp_path / "ycgco_clip.mp4"
    dummy_v.write_bytes(b"mp4")

    # 1. probe_video_ffprobe captures color_space="ycgco", and extract_keyframes_ffmpeg proactively prepends setparams
    def fake_probe_run(cmd: list[str], **_kw: object) -> subprocess.CompletedProcess[str]:
        payload = {
            "streams": [
                {
                    "codec_type": "video",
                    "width": 544,
                    "height": 960,
                    "avg_frame_rate": "10/1",
                    "color_space": "ycgco",
                    "color_transfer": "log316",
                },
                {"codec_type": "audio"},
            ],
            "format": {"duration": "18.6"},
        }
        return subprocess.CompletedProcess(cmd, 0, json.dumps(payload), "")

    monkeypatch.setattr("localalbum_scanner.video_pipeline.subprocess.run", fake_probe_run)
    probed = probe_video_ffprobe(dummy_v)
    assert probed.color_space == "ycgco"
    assert probed.color_transfer == "log316"

    proactive_cmds: list[list[str]] = []

    def fake_ff_proactive(cmd: list[str], **_kw: object) -> subprocess.CompletedProcess[str]:
        proactive_cmds.append(list(cmd))
        for item in cmd:
            if item.endswith("kf_%05d.jpg"):
                p = Path(item.replace("%05d", "00001"))
                p.parent.mkdir(parents=True, exist_ok=True)
                Image.new("RGB", (64, 64), (80, 90, 100)).save(p, format="JPEG")
        return subprocess.CompletedProcess(cmd, 0, "", "[Parsed_showinfo] pts_time:0.500")

    monkeypatch.setattr("localalbum_scanner.video_pipeline.subprocess.run", fake_ff_proactive)
    kfs_proactive = extract_keyframes_ffmpeg(
        dummy_v,
        tmp_path / "proactive_out",
        probed,
        frame_mode="keyframes",
        hwaccel="none",
    )
    assert len(kfs_proactive) == 1
    assert "-max_error_rate" in proactive_cmds[0] and "1.0" in proactive_cmds[0]
    vf_arg = proactive_cmds[0][proactive_cmds[0].index("-vf") + 1]
    assert vf_arg.startswith("setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709,")

    # 2. Reactive retry when probe didn't expose unsupported colorspace/transfer and ffmpeg fails with rc=4294967167
    reactive_vfs: list[str] = []

    def fake_ff_reactive(cmd: list[str], **_kw: object) -> subprocess.CompletedProcess[str]:
        vf = cmd[cmd.index("-vf") + 1]
        reactive_vfs.append(vf)
        if "setparams=" not in vf:
            return subprocess.CompletedProcess(
                cmd,
                4294967167,
                "",
                "Conversion failed!",
            )
        p = Path(cmd[cmd.index("-an") + 1].replace("%05d", "00001"))
        p.parent.mkdir(parents=True, exist_ok=True)
        Image.new("RGB", (64, 64), (110, 120, 130)).save(p, format="JPEG")
        return subprocess.CompletedProcess(cmd, 0, "", "[Parsed_showinfo] pts_time:1.000")

    monkeypatch.setattr("localalbum_scanner.video_pipeline.subprocess.run", fake_ff_reactive)
    rc_r, files_r, _pts = _run_ffmpeg_frame_select(
        dummy_v,
        tmp_path / "reactive_out",
        "scale='min(1280,iw)':-2,showinfo",
    )
    assert rc_r == 0
    assert len(files_r) == 1
    assert len(reactive_vfs) == 2 and reactive_vfs[1].startswith(
        "setparams=colorspace=bt709:color_primaries=bt709:color_trc=bt709,"
    )

    # 3. Damaged audio exits rc=69 after writing 3 keyframes -> preserves partial keyframes instead of dropping
    def fake_ff_rc69_partial(cmd: list[str], **_kw: object) -> subprocess.CompletedProcess[str]:
        for item in cmd:
            if item.endswith("kf_%05d.jpg"):
                for idx in range(1, 4):
                    p = Path(item.replace("%05d", f"{idx:05d}"))
                    p.parent.mkdir(parents=True, exist_ok=True)
                    Image.new("RGB", (64, 64), (idx * 40, 80, 120)).save(p, format="JPEG")
        return subprocess.CompletedProcess(cmd, 69, "", "Decode error rate 0.77 exceeds maximum 0.666667")

    monkeypatch.setattr("localalbum_scanner.video_pipeline.subprocess.run", fake_ff_rc69_partial)
    kfs_partial = extract_keyframes_ffmpeg(
        dummy_v,
        tmp_path / "partial_rc69",
        VideoProbeInfo(duration_ms=10_000, has_audio=True, width=320, height=240, fps=30.0),
        frame_mode="keyframes",
        hwaccel="none",
        audio_wav_path=tmp_path / "partial_audio.wav",
    )
    assert len(kfs_partial) == 3

    # 4. Audio muxing prevents frame output on primary pass, pure-video single-frame fallback succeeds
    noaudio_cmds: list[list[str]] = []

    def fake_ff_audio_blocks(cmd: list[str], **_kw: object) -> subprocess.CompletedProcess[str]:
        noaudio_cmds.append(list(cmd))
        if "-vn" in cmd:
            return subprocess.CompletedProcess(cmd, 69, "", "Audio decode failed")
        for item in cmd:
            if item.endswith("kf_%05d.jpg"):
                p = Path(item.replace("%05d", "00001"))
                p.parent.mkdir(parents=True, exist_ok=True)
                Image.new("RGB", (64, 64), (50, 150, 200)).save(p, format="JPEG")
        return subprocess.CompletedProcess(cmd, 0, "", "[Parsed_showinfo] pts_time:0.000")

    monkeypatch.setattr("localalbum_scanner.video_pipeline.subprocess.run", fake_ff_audio_blocks)
    kfs_noaudio = extract_keyframes_ffmpeg(
        dummy_v,
        tmp_path / "noaudio_fallback",
        VideoProbeInfo(duration_ms=5_000, has_audio=True, width=320, height=240, fps=30.0),
        frame_mode="keyframes",
        hwaccel="none",
        audio_wav_path=tmp_path / "blocked_audio.wav",
    )
    assert len(kfs_noaudio) == 1
    assert "-vn" not in noaudio_cmds[-1]



