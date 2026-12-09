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
