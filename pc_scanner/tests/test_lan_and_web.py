from __future__ import annotations

import io
import json
import logging
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.request
from dataclasses import dataclass
from pathlib import Path
from typing import Any

import numpy as np
import onnx
import pytest
from onnx import TensorProto, helper
from PIL import Image

from localalbum_scanner.cli import (
    build_serve_server,
    main as cli_main,
    run_scan_command,
)
from localalbum_scanner.compactor import Compactor
from localalbum_scanner.lan_server import (
    LanServerConfig,
    LanUpgradeService,
    LocalTestClient,
    create_lan_http_server,
    create_lan_router,
    encode_multipart_form_data,
)
from localalbum_scanner.lease import LeaseManager
from localalbum_scanner.logging_guard import PrivacyLogFilter, sanitize_text
from localalbum_scanner.pipeline import (
    FaceDetection,
    OcrResult,
    PipelineBackends,
    QualityResult,
    SceneResult,
    SemanticResult,
    TextCompanionConfig,
    VlmCaptionResult,
    compute_space_id,
    export_text_companion_package,
    get_semantic_space,
)
from localalbum_scanner.protocol import (
    DELTAS_DIR_REL,
    LIBRARY_JSON_REL,
    LOCALALBUM_DIR,
    MANIFEST_CURRENT_JSON_REL,
    SCAN_LEASE_JSON_REL,
    DeltaOp,
    LibraryMetadata,
    compute_face_key,
    compute_fingerprint_head,
    compute_media_key,
    thumb_rel_path,
)
from localalbum_scanner.snapshot_writer import SnapshotPayload, SnapshotWriter
from localalbum_scanner.transport import LocalFsTransport
from localalbum_scanner.tray import AutoWatchLoop, SystemTrayController
from localalbum_scanner.video_pipeline import AsrResult, AsrSegment
from localalbum_scanner.web_app import (
    WebConsoleConfig,
    WebConsoleService,
    create_combined_http_server,
    create_combined_router,
    create_console_router,
)
from localalbum_scanner.workspace import (
    LOCALALBUM_SESSION_PREFIX,
    SessionWorkspace,
    UploadSessionTracker,
)

REPO_ROOT = Path(__file__).resolve().parents[2]
SCRIPTS_DIR = REPO_ROOT / "scripts"
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import package_model_zip as pmz  # noqa: E402


# ---------------------------------------------------------------------------
# Fake Backends & Media Generators
# ---------------------------------------------------------------------------


@dataclass
class FakeSemanticBackend:
    provider_id: str = "imported:semantic:test-clip"
    model_id: str = "test-clip-b32"
    model_version: int = 2
    embedding_dim: int = 8
    fail_on_call: bool = False

    def embed_images(self, image_paths: list[Path]) -> list[SemanticResult]:
        if self.fail_on_call:
            raise RuntimeError("simulated semantic failure")
        space = get_semantic_space(self)
        out: list[SemanticResult] = []
        for idx, _ in enumerate(image_paths):
            vec = [0.1 * (idx + 1) if i == 0 else 0.05 for i in range(self.embedding_dim)]
            out.append(
                SemanticResult(
                    vector=vec,
                    space_id=space.space_id,
                    codec_id=space.codec_id,
                    format_version=space.format_version,
                    model_version=space.model_version,
                )
            )
        return out


@dataclass
class FakeSceneBackend:
    provider_id: str = "pc:scene:test"
    model_id: str = "places-v1"
    model_version: int = 1

    def classify_scenes(self, image_paths: list[Path]) -> list[SceneResult]:
        return [
            SceneResult(
                scene_type="outdoor_beach",
                media_domain="travel",
                labels=["beach", "sunset"],
                confidence=0.92,
            )
            for _ in image_paths
        ]


@dataclass
class FakeFaceBackend:
    provider_id: str = "pc:face:buffalo"
    model_id: str = "buffalo-l"
    model_version: int = 3

    def detect_faces(self, image_paths: list[Path]) -> list[list[FaceDetection]]:
        emb = [0.25] * 512
        return [
            [
                FaceDetection(
                    box_norm=(0.1, 0.2, 0.4, 0.6),
                    embedding=emb,
                    confidence=0.98,
                )
            ]
            for _ in image_paths
        ]


@dataclass
class FakeOcrBackend:
    provider_id: str = "pc:ocr:rapid"
    model_id: str = "rapid-v4"
    model_version: int = 1

    def recognize_text(self, image_paths: list[Path]) -> list[OcrResult]:
        return [OcrResult(text="SUNSET BOARDWALK", regions=["SUNSET BOARDWALK"], confidence=0.95) for _ in image_paths]


@dataclass
class FakeQualityBackend:
    provider_id: str = "pc:quality:nima"
    model_id: str = "nima-v1"
    model_version: int = 1

    def score_quality(self, image_paths: list[Path]) -> list[QualityResult]:
        return [QualityResult(score=0.88, sharpness=120.0, aesthetic_score=0.85) for _ in image_paths]


class FakeAsrBackend:
    provider_id = "pc:asr:whisper"
    model_id = "faster-whisper-small"
    model_version = 1

    def transcribe(self, audio_wav_path: Path) -> AsrResult:
        assert audio_wav_path.is_file()
        return AsrResult(
            text="hello from the beach",
            segments=[AsrSegment(start_ms=0, end_ms=1000, text="hello from the beach")],
        )


class FakeVlmClient:
    def caption_image(self, image_path: Path, *, prompt: str | None = None) -> VlmCaptionResult:
        return VlmCaptionResult(
            ai_labels=["coastline", "golden_hour"],
            scene_type="coastal_sunset",
            media_domain="travel",
            vlm_summary="Golden hour at the beach",
        )

    def caption_images(self, image_paths: list[Path], *, prompt: str | None = None) -> list[VlmCaptionResult]:
        return [self.caption_image(p, prompt=prompt) for p in image_paths]


def _make_png_bytes(size: tuple[int, int] = (160, 120), color: tuple[int, int, int] = (40, 120, 200)) -> bytes:
    buf = io.BytesIO()
    Image.new("RGB", size, color).save(buf, format="PNG")
    return buf.getvalue()


def _make_synthetic_video_bytes(tmp_path: Path) -> bytes:
    out_mp4 = tmp_path / "synthetic_src.mp4"
    cmd = [
        "ffmpeg",
        "-y",
        "-f",
        "lavfi",
        "-i",
        "testsrc=duration=1.2:size=160x120:rate=10",
        "-f",
        "lavfi",
        "-i",
        "sine=frequency=440:duration=1.2",
        "-c:v",
        "mpeg4",
        "-c:a",
        "aac",
        "-shortest",
        str(out_mp4),
    ]
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False)
    assert proc.returncode == 0, f"ffmpeg failed: {proc.stderr}"
    return out_mp4.read_bytes()


def _make_text_encoder_onnx(input_names: list[str], seq_len: int = 32, embedding_dim: int = 8) -> bytes:
    inputs = [
        helper.make_tensor_value_info(name, TensorProto.INT64, ["B", seq_len])
        for name in input_names
    ]
    outputs = [
        helper.make_tensor_value_info("text_embeds", TensorProto.FLOAT, ["B", embedding_dim])
    ]
    nodes = [
        helper.make_node("Cast", inputs=[input_names[0]], outputs=["cast_ids"], to=TensorProto.FLOAT),
        helper.make_node("ReduceMean", inputs=["cast_ids"], outputs=["pooled"], axes=[1], keepdims=1),
    ]
    w = onnx.numpy_helper.from_array(np.ones((1, embedding_dim), dtype=np.float32) * 0.01, name="proj_w")
    nodes.append(helper.make_node("MatMul", inputs=["pooled", "proj_w"], outputs=["text_embeds"]))
    graph = helper.make_graph(nodes, "text_encoder", inputs, outputs, initializer=[w])
    model = helper.make_model(graph, opset_imports=[helper.make_opsetid("", 17)])
    model.ir_version = 9
    return model.SerializeToString()


def _build_full_backends(*, fail_semantic: bool = False) -> PipelineBackends:
    return PipelineBackends(
        semantic=FakeSemanticBackend(fail_on_call=fail_semantic),
        scene=FakeSceneBackend(),
        face=FakeFaceBackend(),
        ocr=FakeOcrBackend(),
        quality=FakeQualityBackend(),
        vlm=FakeVlmClient(),
        asr=FakeAsrBackend(),
    )


# ---------------------------------------------------------------------------
# Task 13: LAN Upgrade Server Tests
# ---------------------------------------------------------------------------


def test_lan_image_and_chunked_video_upgrade_returns_results_and_leaves_zero_temp_files(
    tmp_path: Path,
) -> None:
    ws_tmp = tmp_path / "ws_tmp"
    ws_tmp.mkdir()
    media_key = "a" * 64
    backends = _build_full_backends()
    service = LanUpgradeService(
        config=LanServerConfig(base_tmp=ws_tmp),
        backends=backends,
    )

    with LocalTestClient(create_lan_router(service)) as client:
        # 1. Capabilities
        cap_resp = client.get("/api/lan/v1/capabilities")
        assert cap_resp.status_code == 200
        cap = cap_resp.json()
        assert cap["statelessFaceClustering"] is True
        expected_space_id = compute_space_id("imported:semantic:test-clip", "test-clip-b32", 2, 8)
        assert cap["activeSpaceId"] == expected_space_id
        assert cap["spaceId"] == expected_space_id
        assert cap["slots"]["core:semantic"]["available"] is True
        assert cap["slots"]["core:face"]["available"] is True
        assert cap["slots"]["core:ocr"]["available"] is True
        assert cap["slots"]["core:scene"]["available"] is True
        assert cap["slots"]["core:quality"]["available"] is True

        # 2. Image upgrade success + zero temp residue
        png_bytes = _make_png_bytes()
        img_resp = client.post(
            "/api/lan/v1/upgrade/image",
            files={"file": ("IMG_0001.png", png_bytes, "image/png")},
            data={"mediaKey": media_key, "runVlm": "true"},
        )
        assert img_resp.status_code == 200
        img_json = img_resp.json()
        assert img_json["syncTier"] == "PC_HIGH"
        assert len(img_json["embeddings"]) == 1
        assert img_json["embeddings"][0]["spaceId"] == expected_space_id
        assert img_json["embeddings"][0]["syncTier"] == "PC_HIGH"
        assert img_json["ocrText"] == "SUNSET BOARDWALK"
        assert img_json["sceneType"] == "coastal_sunset"
        assert img_json["mediaDomain"] == "travel"
        assert img_json["qualityScore"] == pytest.approx(0.88)
        assert "beach" in img_json["aiLabels"] and "coastline" in img_json["aiLabels"]
        assert len(img_json["faces"]) == 1
        face_item = img_json["faces"][0]
        assert face_item["faceKey"] == compute_face_key(media_key, (0.1, 0.2, 0.4, 0.6))
        assert len(face_item["embedding"]) == 512
        # PC performs NO cross-request clustering
        assert "clusterId" not in face_item
        assert "clusterUuid" not in face_item
        assert "personName" not in face_item
        assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []

        # 3. Simulated error during image upgrade still cleans temp workspace
        fail_service = LanUpgradeService(
            config=LanServerConfig(base_tmp=ws_tmp),
            backends=_build_full_backends(fail_semantic=True),
        )
        with LocalTestClient(create_lan_router(fail_service)) as fail_client:
            err_resp = fail_client.post(
                "/api/lan/v1/upgrade/image",
                files={"file": ("broken.png", png_bytes, "image/png")},
            )
            assert err_resp.status_code == 500
            assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []

        # 4. Chunked video upload + process + zero temp residue
        video_bytes = _make_synthetic_video_bytes(tmp_path)
        mid = len(video_bytes) // 2
        up1 = client.post(
            "/api/lan/v1/upgrade/video/upload",
            files={"file": ("holiday.mp4", video_bytes[:mid], "video/mp4")},
            data={"sessionId": "vid-sess-1", "chunkIndex": "0", "isLast": "false"},
        )
        assert up1.status_code == 200
        assert up1.json()["sessionId"] == "vid-sess-1"
        assert up1.json()["totalBytes"] == mid

        up2 = client.post(
            "/api/lan/v1/upgrade/video/upload",
            files={"file": ("holiday.mp4", video_bytes[mid:], "video/mp4")},
            data={"sessionId": "vid-sess-1", "chunkIndex": "1", "isLast": "true"},
        )
        assert up2.status_code == 200
        assert up2.json()["totalBytes"] == len(video_bytes)
        assert len(list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*"))) == 1

        proc_resp = client.post(
            "/api/lan/v1/upgrade/video/process",
            json={"sessionId": "vid-sess-1", "mediaKey": media_key},
        )
        assert proc_resp.status_code == 200
        proc_json = proc_resp.json()
        assert proc_json["syncTier"] == "PC_HIGH"
        assert len(proc_json["segmentEmbeddings"]) >= 1
        assert proc_json["segmentEmbeddings"][0]["spaceId"] == expected_space_id
        assert proc_json["asrText"] == "hello from the beach"
        assert proc_json["ocrText"] == "SUNSET BOARDWALK"
        assert proc_json["vlmSummary"] == "Golden hour at the beach"
        assert len(proc_json["timelineMarkers"]) >= 1
        assert proc_json["featureStore"][0]["pluginId"] == "video:timeline_markers"
        assert len(proc_json["faces"]) == 1
        assert proc_json["faces"][0]["faceKey"] == compute_face_key(media_key, (0.1, 0.2, 0.4, 0.6))
        assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []

        # Re-processing same session fails with 404
        missing_proc = client.post(
            "/api/lan/v1/upgrade/video/process",
            json={"sessionId": "vid-sess-1"},
        )
        assert missing_proc.status_code == 404

        # Invalid session_id returns 400
        bad_up = client.post(
            "/api/lan/v1/upgrade/video/upload",
            files={"file": ("bad.mp4", b"123", "video/mp4")},
            data={"sessionId": "../evil", "chunkIndex": "0"},
        )
        assert bad_up.status_code == 400

        # 5. Simulated failure inside video process still cleans temp workspace
        def failing_video_fn(*args: Any, **kwargs: Any) -> Any:
            raise RuntimeError("video decode exploded")

        fail_vid_svc = LanUpgradeService(
            config=LanServerConfig(base_tmp=ws_tmp),
            backends=backends,
            process_video_fn=failing_video_fn,
        )
        with LocalTestClient(create_lan_router(fail_vid_svc)) as fv_client:
            fv_client.post(
                "/api/lan/v1/upgrade/video/upload",
                files={"file": ("err.mp4", b"fakevideo", "video/mp4")},
                data={"sessionId": "vid-err-1", "chunkIndex": "0", "isLast": "true"},
            )
            assert len(list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*"))) == 1
            err_proc = fv_client.post(
                "/api/lan/v1/upgrade/video/process",
                json={"sessionId": "vid-err-1"},
            )
            assert err_proc.status_code == 500
            assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_lan_abandoned_chunked_video_upload_reaped_after_ttl(tmp_path: Path) -> None:
    ws_tmp = tmp_path / "ws_ttl"
    ws_tmp.mkdir()
    clock = [1_000_000]
    service = LanUpgradeService(
        config=LanServerConfig(base_tmp=ws_tmp, upload_ttl_seconds=120.0),
        backends=_build_full_backends(),
        now_ms_fn=lambda: clock[0],
    )

    with LocalTestClient(create_lan_router(service)) as client:
        up = client.post(
            "/api/lan/v1/upgrade/video/upload",
            files={"file": ("dropped.mp4", b"partial-chunk-bytes", "video/mp4")},
            data={"sessionId": "abandoned-1", "chunkIndex": "0", "isLast": "false"},
        )
        assert up.status_code == 200
        sess_dir = ws_tmp / f"{LOCALALBUM_SESSION_PREFIX}abandoned-1"
        assert sess_dir.is_dir()

        # Touch at 90s -> still alive
        clock[0] += 90_000
        assert service.reap_expired_uploads() == []
        up_keepalive = client.post(
            "/api/lan/v1/upgrade/video/upload",
            files={"file": ("dropped.mp4", b"more-bytes", "video/mp4")},
            data={"sessionId": "abandoned-1", "chunkIndex": "1", "isLast": "false"},
        )
        assert up_keepalive.status_code == 200
        assert sess_dir.is_dir()

        # Advance > 120s with no activity -> reaper deletes workspace
        clock[0] += 125_000
        reaped = service.reap_expired_uploads()
        assert reaped == ["abandoned-1"]
        assert not sess_dir.exists()
        assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []

        # Subsequent /process returns 404
        proc = client.post(
            "/api/lan/v1/upgrade/video/process",
            json={"sessionId": "abandoned-1"},
        )
        assert proc.status_code == 404


def test_lan_text_package_endpoint_serves_valid_v2_zip(tmp_path: Path) -> None:
    onnx_bytes = _make_text_encoder_onnx(["input_ids"], seq_len=32, embedding_dim=8)
    vocab_bytes = json.dumps({"<|startoftext|>": 49406, "<|endoftext|>": 49407}).encode("utf-8")
    merges_bytes = b"#version: 0.2\na b\n"
    cfg = TextCompanionConfig(
        provider_id="imported:semantic:test-clip",
        model_id="test-clip-b32",
        display_name="Test CLIP Companion",
        model_version=2,
        embedding_dim=8,
        tokenizer_type="byte_bpe",
        text_model_bytes=onnx_bytes,
        max_seq_len=32,
        context_length=32,
        vocab_bytes=vocab_bytes,
        merges_bytes=merges_bytes,
    )
    zip_path = tmp_path / "text_package.zip"
    export_text_companion_package(cfg, zip_path)

    service = LanUpgradeService(
        config=LanServerConfig(base_tmp=tmp_path),
        backends=_build_full_backends(),
        text_packages={cfg.space_id: zip_path},
    )

    with LocalTestClient(create_lan_router(service)) as client:
        caps = client.get("/api/lan/v1/capabilities").json()
        assert caps["textPackageAvailable"] is True
        assert cfg.space_id in caps["availableSpaceIds"]

        dl = client.get(f"/api/lan/v1/models/{cfg.space_id}/text_package.zip")
        assert dl.status_code == 200
        assert "application/zip" in dl.headers.get("content-type", "")
        downloaded_path = tmp_path / "downloaded_text_package.zip"
        downloaded_path.write_bytes(dl.content)

        # Validate directly via scripts/package_model_zip.py::validate_zip
        report = pmz.validate_zip(downloaded_path)
        assert report.manifest["schemaVersion"] == 2
        assert report.manifest["mode"] == "text_only_companion"
        assert "visualModel" not in report.manifest["files"]

        missing = client.get("/api/lan/v1/models/sem:unknown-space/text_package.zip")
        assert missing.status_code == 404


def test_real_threading_http_server_lan_and_ttl_reaper(tmp_path: Path) -> None:
    ws_tmp = tmp_path / "ws_http"
    ws_tmp.mkdir()
    clock = [1_000_000]
    service = LanUpgradeService(
        config=LanServerConfig(
            host="127.0.0.1",
            port=0,
            base_tmp=ws_tmp,
            upload_ttl_seconds=120.0,
            reaper_interval_seconds=0.05,
        ),
        backends=_build_full_backends(),
        now_ms_fn=lambda: clock[0],
    )
    with create_lan_http_server(service, host="127.0.0.1", port=0) as srv:
        with urllib.request.urlopen(f"{srv.base_url}/api/lan/v1/capabilities") as resp:
            assert resp.status == 200
            caps = json.loads(resp.read().decode("utf-8"))
            assert caps["statelessFaceClustering"] is True

        ct, body = encode_multipart_form_data(
            fields={"sessionId": "tcp-abandoned", "chunkIndex": "0"},
            files={"file": ("clip.mp4", b"tcp-bytes", "video/mp4")},
        )
        req = urllib.request.Request(
            f"{srv.base_url}/api/lan/v1/upgrade/video/upload",
            data=body,
            headers={"Content-Type": ct},
            method="POST",
        )
        with urllib.request.urlopen(req) as resp:
            assert resp.status == 200

        sess_dir = ws_tmp / f"{LOCALALBUM_SESSION_PREFIX}tcp-abandoned"
        assert sess_dir.is_dir()

        # Advance virtual clock past 120s and let background reaper thread sweep it
        clock[0] += 130_000
        import time

        deadline = time.monotonic() + 2.0
        while sess_dir.exists() and time.monotonic() < deadline:
            time.sleep(0.02)
        assert not sess_dir.exists()


# ---------------------------------------------------------------------------
# Task 13: Web Console & Static Assets Tests
# ---------------------------------------------------------------------------


def test_web_console_rejects_nested_library_root_and_has_no_gallery_browse_routes(
    tmp_path: Path,
) -> None:
    lib_parent = tmp_path / "nas_photos"
    lib_parent.mkdir()
    lib_child = lib_parent / "2026"
    lib_child.mkdir()
    lib_other = tmp_path / "t7_archive"
    lib_other.mkdir()
    ancestor_lib = tmp_path / "existing_portable"
    (ancestor_lib / LOCALALBUM_DIR).mkdir(parents=True)
    nested_inside_existing = ancestor_lib / "sub"
    nested_inside_existing.mkdir()

    executed_scans: list[dict[str, Any]] = []

    def fake_scan_runner(job: dict[str, Any], update_progress: Any) -> dict[str, Any]:
        executed_scans.append(job)
        update_progress(0.5, 5, 10, "core:semantic")
        return {"processedCount": 10, "totalCount": 10}

    cfg = WebConsoleConfig(
        config_path=tmp_path / "console_config.json",
        run_scans_inline=True,
    )
    console = WebConsoleService(config=cfg, scan_runner=fake_scan_runner)
    router = create_console_router(console)

    # Assert ZERO gallery / media / photo / thumbnail routes exist
    forbidden_fragments = ("gallery", "media", "photo", "thumb", "browse", "download")
    for _, pattern in router.route_patterns:
        lower_pat = pattern.lower()
        assert not any(frag in lower_pat for frag in forbidden_fragments), (
            f"Forbidden gallery/media route exposed: {pattern}"
        )

    with LocalTestClient(router) as client:
        # Static HTML/JS/CSS serving
        idx = client.get("/")
        assert idx.status_code == 200
        assert "LocalAlbum PC Companion" in idx.text
        assert client.get("/static/app.js").status_code == 200
        assert client.get("/static/styles.css").status_code == 200
        assert client.get("/static/../pyproject.toml").status_code == 404

        # Gallery paths must 404
        for bad_route in ("/api/gallery", "/api/media", "/api/photos", "/thumbs/grid"):
            assert client.get(bad_route).status_code == 404

        # Add valid root
        add1 = client.post(
            "/api/console/libraries",
            json={"path": str(lib_parent), "alias": "NAS Photos"},
        )
        assert add1.status_code == 200
        lib1_id = add1.json()["library"]["id"]

        # Reject nested child, parent overlap, duplicate, and ancestor `.localalbum/` with HTTP 400
        for bad_path in (
            str(lib_child),
            str(lib_parent),
            str(tmp_path),
            str(nested_inside_existing),
        ):
            bad_resp = client.post("/api/console/libraries", json={"path": bad_path})
            assert bad_resp.status_code == 400

        # Sibling non-nested root succeeds
        add2 = client.post(
            "/api/console/libraries",
            json={"path": str(lib_other), "alias": "T7"},
        )
        assert add2.status_code == 200
        assert len(client.get("/api/console/libraries").json()["libraries"]) == 2

        # Delete library
        del_resp = client.delete(f"/api/console/libraries/{lib1_id}")
        assert del_resp.status_code == 200
        assert len(client.get("/api/console/libraries").json()["libraries"]) == 1

        # Ignore rules + invalid regex rejection
        ig_ok = client.put(
            "/api/console/ignore-rules",
            json={"ignoreDirNames": [".thumbnails", "temp"], "ignorePatterns": [r"^IMG_TMP_"]},
        )
        assert ig_ok.status_code == 200
        assert "temp" in ig_ok.json()["ignoreDirNames"]
        assert client.put(
            "/api/console/ignore-rules",
            json={"ignorePatterns": ["[unclosed"]},
        ).status_code == 400

        # Models config + apiKey non-leakage
        mod_put = client.put(
            "/api/console/models",
            json={
                "device": "cuda",
                "slots": {"core:semantic": {"providerId": "pc:clip:vitb32"}},
                "vlm": {
                    "enabled": True,
                    "baseUrl": "http://127.0.0.1:8000/v1",
                    "model": "Qwen2.5-VL-7B",
                    "apiKey": "sk-secret-key",
                },
            },
        )
        assert mod_put.status_code == 200
        mod_get = client.get("/api/console/models").json()
        assert mod_get["device"] == "cuda"
        assert mod_get["batchConfig"]["batch_size"] == 32
        assert mod_get["vlm"]["hasApiKey"] is True
        assert "sk-secret-key" not in json.dumps(mod_get)
        assert client.put("/api/console/models", json={"device": "tpu"}).status_code == 400

        scan_put = client.put(
            "/api/console/scan-settings",
            json={"imageBatchSize": 24, "ocrBatchSize": 6},
        )
        assert scan_put.status_code == 200
        scan_body = scan_put.json()
        assert scan_body["imageBatchSize"] == 24
        assert scan_body["ocrBatchSize"] == 6
        assert scan_body["deviceDefaults"]["imageBatchSize"] == 32
        assert client.get("/api/console/models").json()["batchConfig"]["batch_size"] == 24
        assert client.put(
            "/api/console/scan-settings",
            json={"imageBatchSize": 0},
        ).status_code == 400
        assert client.put(
            "/api/console/scan-settings",
            json={"useDeviceDefaults": True},
        ).json()["imageBatchSize"] == 32

        # Watch toggle
        w_put = client.put(
            "/api/console/watch",
            json={"autoWatch": False, "pollIntervalSeconds": 10},
        )
        assert w_put.status_code == 200
        assert w_put.json()["autoWatch"] is False

        # Scan triggers + progress + SSE events
        for mode in ("full", "incremental", "stage-upgrade", "compact"):
            scan_resp = client.post("/api/console/scans", json={"mode": mode})
            assert scan_resp.status_code == 200
            assert scan_resp.json()["status"] == "completed"
            assert scan_resp.json()["mode"] == mode

        assert len(executed_scans) == 4
        assert client.post("/api/console/scans", json={"mode": "invalid"}).status_code == 400

        prog = client.get("/api/console/progress")
        assert prog.status_code == 200
        assert prog.json()["progress"] == 1.0

        sse = client.get("/api/console/events")
        assert sse.status_code == 200
        assert "text/event-stream" in sse.headers.get("content-type", "")
        assert "data: " in sse.text

    # Combined router mounts both LAN and Console routes cleanly
    combined = create_combined_router(
        LanUpgradeService(config=LanServerConfig(base_tmp=tmp_path)),
        console,
    )
    with LocalTestClient(combined) as comb_client:
        assert comb_client.get("/api/lan/v1/capabilities").status_code == 200
        assert comb_client.get("/").status_code == 200


# ---------------------------------------------------------------------------
# Task 13: Tray & CLI Tests
# ---------------------------------------------------------------------------


def test_tray_auto_watch_loop_and_headless_safety(tmp_path: Path) -> None:
    mount_a = tmp_path / "usb_drive_a"
    mount_b = tmp_path / "usb_drive_b"
    mount_a.mkdir()
    # mount_b does not exist yet

    triggered: list[Path] = []
    loop = AutoWatchLoop(
        roots=[mount_a, mount_b],
        poll_interval_seconds=1.0,
        on_mount_fn=lambda p: triggered.append(p) or "ok",
    )

    events1 = loop.poll_once()
    assert len(events1) == 1
    assert events1[0].status == "triggered"
    assert triggered == [mount_a.resolve()]

    # Second poll does not re-trigger already mounted root
    assert loop.poll_once() == []

    # Mount B appears -> triggers B
    mount_b.mkdir()
    events2 = loop.poll_once()
    assert [e.root for e in events2] == [mount_b.resolve()]

    # Unmount A then remount A -> triggers A again
    mount_a.rmdir()
    assert loop.poll_once() == []
    mount_a.mkdir()
    events3 = loop.poll_once()
    assert [e.root for e in events3] == [mount_a.resolve()]

    # Tray controller toggles watch without needing pystray GUI
    ctrl = SystemTrayController(watch_loop=loop)
    assert ctrl.toggle_auto_watch() is False
    assert loop.poll_once() == []
    assert ctrl.toggle_auto_watch() is True


def test_cli_scan_compact_serve_and_startup_orphan_sweep(tmp_path: Path) -> None:
    ws_tmp = tmp_path / "cli_tmp"
    ws_tmp.mkdir()
    orphan = ws_tmp / f"{LOCALALBUM_SESSION_PREFIX}crashed123"
    orphan.mkdir()
    (orphan / "leak.mp4").write_bytes(b"residual")

    lib_root = tmp_path / "portable_lib"
    lib_root.mkdir()
    (lib_root / "2026" / "DCIM").mkdir(parents=True)
    (lib_root / "2026" / "DCIM" / "IMG_0001.png").write_bytes(_make_png_bytes())
    (lib_root / ".thumbnails").mkdir()
    (lib_root / ".thumbnails" / "ignored.jpg").write_bytes(b"ignored")

    # 1. `scan` command sweeps orphan, installs PrivacyLogFilter, scans & releases lease
    rc_scan = cli_main(
        ["--tmp-dir", str(ws_tmp), "scan", "--library", str(lib_root), "--mode", "full"]
    )
    assert rc_scan == 0
    assert not orphan.exists()
    assert any(isinstance(f, PrivacyLogFilter) for f in logging.getLogger().filters)
    assert (lib_root / LIBRARY_JSON_REL).is_file()
    assert (lib_root / MANIFEST_CURRENT_JSON_REL).is_file()
    assert not (lib_root / SCAN_LEASE_JSON_REL).exists()

    transport = LocalFsTransport(lib_root)
    meta = LibraryMetadata.from_json(transport.read_bytes(LIBRARY_JSON_REL).decode("utf-8"))
    compactor = Compactor(transport)
    payload, manifest = compactor.load_current_snapshot()
    assert manifest is not None
    assert len(payload.media) == 1
    assert payload.media[0]["relativePath"] == "2026/DCIM/IMG_0001.png"

    # Write a delta op and run `compact` command
    mk = payload.media[0]["mediaKey"]
    op = DeltaOp(
        opId="op-fav-1",
        deviceId="phone-1",
        timestampMs=5000,
        opType="FAVORITE",
        payload={"mediaKey": mk, "isFavorite": True},
    )
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/phone-1.ndjson",
        (op.to_json() + "\n").encode("utf-8"),
    )
    rc_compact = cli_main(["--tmp-dir", str(ws_tmp), "compact", "--library", str(lib_root)])
    assert rc_compact == 0
    assert not (lib_root / SCAN_LEASE_JSON_REL).exists()
    payload2, _ = compactor.load_current_snapshot()
    assert payload2.media[0]["isFavorite"] is True

    # 3. `serve --check` verifies combined server startup & clean shutdown
    rc_serve = cli_main(
        [
            "--tmp-dir",
            str(ws_tmp),
            "serve",
            "--host",
            "127.0.0.1",
            "--port",
            "0",
            "--check",
        ]
    )
    assert rc_serve == 0


# ---------------------------------------------------------------------------
# M1 LOW Hardening Regression Tests (workspace.py & logging_guard.py)
# ---------------------------------------------------------------------------


def test_upload_session_tracker_isolates_cleanup_exceptions(tmp_path: Path, monkeypatch) -> None:
    clock = [1_000_000]
    tracker = UploadSessionTracker(
        base_tmp=tmp_path,
        default_ttl_seconds=120.0,
        now_ms_fn=lambda: clock[0],
    )
    s1 = tracker.create_session("fail-sess")
    s2 = tracker.create_session("ok-sess")

    def boom_cleanup() -> None:
        raise OSError("simulated cleanup failure")

    monkeypatch.setattr(s1.workspace, "cleanup", boom_cleanup)
    clock[0] += 130_000

    with pytest.raises(OSError, match="simulated cleanup failure"):
        tracker.reap_expired()

    # Session 2 MUST still have been cleaned up and both IDs discarded from _closing
    assert not s2.path.exists()
    assert tracker._closing == set()
    SessionWorkspace(base_tmp=tmp_path, session_id="fail-sess").cleanup()
    reused1 = tracker.create_session("fail-sess")
    reused2 = tracker.create_session("ok-sess")
    assert reused1.path.exists() and reused2.path.exists()

    # Same isolation guarantee for close_all()
    monkeypatch.setattr(reused1.workspace, "cleanup", boom_cleanup)
    with pytest.raises(OSError, match="simulated cleanup failure"):
        tracker.close_all()
    assert not reused2.path.exists()
    assert tracker._closing == set()
    # Clean up remaining dir for fail-sess manually after monkeypatch test
    SessionWorkspace(base_tmp=tmp_path, session_id="fail-sess").cleanup()


def test_logging_guard_hardening_ratio_slash_and_spaced_uris() -> None:
    ratio_msg = sanitize_text("ratio 10 / 20 while processing IMG_0001.jpg")
    assert ratio_msg == "ratio 10 / 20 while processing [FILE_REDACTED]"

    ext_spaced = sanitize_text("reading ext://lib-1/My Family Photos/IMG 0001.jpg failed")
    assert ext_spaced == "reading [PATH_REDACTED] failed"

    smb_spaced = sanitize_text("uploading smb://192.168.1.10/My Share/Holiday Clip 01.mp4 ok")
    assert smb_spaced == "uploading [PATH_REDACTED] ok"

    file_spaced = sanitize_text("opening file:///mnt/t7/My Photos/IMG 0002.heic done")
    assert file_spaced == "opening [PATH_REDACTED] done"


def test_fastapi_adapter_and_package_reexports(monkeypatch, tmp_path: Path) -> None:
    import types
    import localalbum_scanner
    from localalbum_scanner.lan_server import create_fastapi_app
    from localalbum_scanner.web_app import create_combined_fastapi_app

    # Top-level lazy re-exports work cleanly
    assert localalbum_scanner.LanUpgradeService is LanUpgradeService
    assert localalbum_scanner.WebConsoleService is WebConsoleService
    assert localalbum_scanner.AutoWatchLoop is AutoWatchLoop

    # Without fastapi installed, clear RuntimeError is raised
    with pytest.raises(RuntimeError, match="fastapi is required"):
        create_fastapi_app()

    # With a minimal stub fastapi module, verify all LAN + Console routes register cleanly
    registered_routes: list[tuple[str, str]] = []

    class _FakeFastAPI:
        def __init__(self, **kwargs: Any) -> None:
            self.kwargs = kwargs

        def get(self, path: str):
            def _dec(fn):
                registered_routes.append(("GET", path))
                return fn

            return _dec

        def post(self, path: str):
            def _dec(fn):
                registered_routes.append(("POST", path))
                return fn

            return _dec

        def put(self, path: str):
            def _dec(fn):
                registered_routes.append(("PUT", path))
                return fn

            return _dec

        def delete(self, path: str):
            def _dec(fn):
                registered_routes.append(("DELETE", path))
                return fn

            return _dec

    fake_fastapi = types.ModuleType("fastapi")
    fake_fastapi.FastAPI = _FakeFastAPI
    fake_fastapi.HTTPException = Exception
    fake_fastapi.Request = object
    fake_fastapi.Response = object
    fake_responses = types.ModuleType("fastapi.responses")
    fake_responses.StreamingResponse = object

    monkeypatch.setitem(sys.modules, "fastapi", fake_fastapi)
    monkeypatch.setitem(sys.modules, "fastapi.responses", fake_responses)

    app = create_combined_fastapi_app(
        LanUpgradeService(config=LanServerConfig(base_tmp=tmp_path)),
        WebConsoleService(config=WebConsoleConfig(config_path=tmp_path / "cfg.json")),
    )
    assert hasattr(app, "kwargs") and "lifespan" in app.kwargs
    assert ("GET", "/api/lan/v1/capabilities") in registered_routes
    assert ("POST", "/api/lan/v1/upgrade/image") in registered_routes
    assert ("POST", "/api/lan/v1/upgrade/video/upload") in registered_routes
    assert ("POST", "/api/lan/v1/upgrade/video/process") in registered_routes
    assert ("GET", "/api/lan/v1/models/{space_id}/text_package.zip") in registered_routes
    assert ("GET", "/") in registered_routes
    assert ("POST", "/api/console/libraries") in registered_routes
    assert ("GET", "/api/console/events") in registered_routes


# ---------------------------------------------------------------------------
# M4 Iteration 2 Regression Tests
# ---------------------------------------------------------------------------


def test_cli_double_full_scan_upserts_idempotently_persists_ai_video_and_thumbs(
    tmp_path: Path,
) -> None:
    ws_tmp = tmp_path / "ws_scan"
    ws_tmp.mkdir()
    lib_root = tmp_path / "media_lib"
    (lib_root / "2026" / "Trip").mkdir(parents=True)
    img_rel = "2026/Trip/beach.png"
    vid_rel = "2026/Trip/clip.mp4"
    (lib_root / img_rel).write_bytes(_make_png_bytes((320, 240)))
    (lib_root / vid_rel).write_bytes(_make_synthetic_video_bytes(tmp_path))

    backends = _build_full_backends()

    summary1 = run_scan_command(
        lib_root,
        mode="full",
        backends=backends,
        run_vlm=True,
        base_tmp=ws_tmp,
    )
    summary2 = run_scan_command(
        lib_root,
        mode="full",
        backends=backends,
        run_vlm=True,
        base_tmp=ws_tmp,
    )
    assert summary1["mediaCount"] == 2
    assert summary2["mediaCount"] == 2
    assert summary2["processedCount"] == 2
    assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []

    transport = LocalFsTransport(lib_root)
    compactor = Compactor(transport)
    payload, manifest = compactor.load_current_snapshot()
    assert manifest is not None
    assert len(payload.media) == 2

    # Zero duplicate rows after two full scans
    assert len(payload.embeddings) == 1
    assert len(payload.fts) == 2
    assert len(payload.analysis_state) == 10  # 5 core stages x 2 media items
    assert len(payload.faces) == 2  # 1 face on image + 1 deduped face on video
    assert len(payload.video_segment_embeddings) >= 1
    assert len(payload.feature_store) == 1
    assert payload.feature_store[0]["pluginId"] == "video:timeline_markers"

    media_by_rel = {row["relativePath"]: row for row in payload.media}
    img_row = media_by_rel[img_rel]
    vid_row = media_by_rel[vid_rel]

    assert img_row["syncTier"] == "PC_HIGH"
    assert img_row["ocrText"] == "SUNSET BOARDWALK"
    assert img_row["sceneType"] == "coastal_sunset"
    assert img_row["mediaDomain"] == "travel"
    assert img_row["qualityScore"] == pytest.approx(0.88)
    assert img_row["vlmSummary"] == "Golden hour at the beach"
    assert "beach" in img_row["aiLabels"] and "coastline" in img_row["aiLabels"]

    assert vid_row["syncTier"] == "PC_HIGH"
    assert vid_row["ocrText"] == "SUNSET BOARDWALK"
    assert vid_row["sceneType"] == "outdoor_beach"
    assert vid_row["mediaDomain"] == "travel"
    assert vid_row["qualityScore"] == pytest.approx(0.88)
    assert vid_row["vlmSummary"] == "Golden hour at the beach"
    assert "beach" in vid_row["aiLabels"] and "coastline" in vid_row["aiLabels"]

    # Both image and video WebP thumbnails were generated and written
    for m_row in (img_row, vid_row):
        mk = m_row["mediaKey"]
        assert transport.exists(thumb_rel_path("grid", mk))
        assert transport.exists(thumb_rel_path("preview", mk))

    img_face = next(f for f in payload.faces if f["filePath"] == img_row["filePath"])
    assert transport.exists(thumb_rel_path("faces", img_face["faceKey"]))

    # Empty backends must NOT falsely mark unscanned media as PC_HIGH
    empty_lib = tmp_path / "empty_backend_lib"
    empty_lib.mkdir()
    (empty_lib / "plain.png").write_bytes(_make_png_bytes())
    (empty_lib / "plain.mp4").write_bytes(b"not-scanned-no-backends")
    run_scan_command(empty_lib, mode="full", backends=PipelineBackends(), base_tmp=ws_tmp)
    empty_payload, _ = Compactor(LocalFsTransport(empty_lib)).load_current_snapshot()
    assert {r["relativePath"]: r["syncTier"] for r in empty_payload.media} == {
        "plain.png": "LOCAL",
        "plain.mp4": "LOCAL",
    }

    # Corrupt video with active backends degrades gracefully without crashing or setting PC_HIGH
    corrupt_lib = tmp_path / "corrupt_vid_lib"
    corrupt_lib.mkdir()
    (corrupt_lib / "good.png").write_bytes(_make_png_bytes())
    (corrupt_lib / "broken.mp4").write_bytes(b"corrupt-mp4-bytes")
    run_scan_command(corrupt_lib, mode="full", backends=backends, base_tmp=ws_tmp)
    corrupt_payload, _ = Compactor(LocalFsTransport(corrupt_lib)).load_current_snapshot()
    corrupt_media = {r["relativePath"]: r for r in corrupt_payload.media}
    assert corrupt_media["good.png"]["syncTier"] == "PC_HIGH"
    assert corrupt_media["broken.mp4"]["syncTier"] == "LOCAL"
    assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_build_serve_server_wires_scan_runner_and_executes_scans_over_http(
    tmp_path: Path,
) -> None:
    ws_tmp = tmp_path / "serve_tmp"
    ws_tmp.mkdir()
    lib_root = tmp_path / "serve_lib"
    lib_root.mkdir()
    (lib_root / "kept.png").write_bytes(_make_png_bytes())
    (lib_root / "skip_me.png").write_bytes(_make_png_bytes())

    srv = build_serve_server(
        host="127.0.0.1",
        port=0,
        config_path=tmp_path / "console.json",
        base_tmp=ws_tmp,
        backends=_build_full_backends(),
    )
    with srv:
        def _http_json(method: str, path: str, body: dict[str, Any] | None = None) -> dict[str, Any]:
            data = json.dumps(body).encode("utf-8") if body is not None else None
            headers = {"Content-Type": "application/json"} if body is not None else {}
            req = urllib.request.Request(
                f"{srv.base_url}{path}",
                data=data,
                headers=headers,
                method=method,
            )
            with urllib.request.urlopen(req) as resp:
                return json.loads(resp.read().decode("utf-8"))

        added = _http_json("POST", "/api/console/libraries", {"path": str(lib_root), "alias": "ServeLib"})
        assert added["library"]["path"] == str(lib_root.resolve())

        _http_json(
            "PUT",
            "/api/console/ignore-rules",
            {"ignoreDirNames": [".thumbnails"], "ignorePatterns": [r"^skip_me"]},
        )

        scan_resp = _http_json("POST", "/api/console/scans", {"mode": "full"})
        assert scan_resp["mode"] == "full"

        deadline = time.monotonic() + 10.0
        progress = scan_resp
        while progress.get("running") and time.monotonic() < deadline:
            time.sleep(0.02)
            progress = _http_json("GET", "/api/console/progress")

        assert progress["running"] is False
        assert progress["status"] == "completed"
        assert progress["lastError"] is None
        assert progress["processedCount"] == 1
        assert progress["totalCount"] == 1

        payload, manifest = Compactor(LocalFsTransport(lib_root)).load_current_snapshot()
        assert manifest is not None
        assert [r["relativePath"] for r in payload.media] == ["kept.png"]
        assert payload.media[0]["syncTier"] == "PC_HIGH"

        # Compact mode through console also succeeds
        compact_resp = _http_json("POST", "/api/console/scans", {"mode": "compact"})
        deadline = time.monotonic() + 10.0
        while compact_resp.get("running") and time.monotonic() < deadline:
            time.sleep(0.02)
            compact_resp = _http_json("GET", "/api/console/progress")
        assert compact_resp["status"] == "completed"
        assert compact_resp["mode"] == "compact"
    assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_web_app_js_listens_for_named_progress_sse_events() -> None:
    app_js = (REPO_ROOT / "pc_scanner" / "web" / "static" / "app.js").read_text(encoding="utf-8")
    assert 'addEventListener("progress"' in app_js
    assert "onmessage" in app_js


def test_web_console_shutdown_button_and_idle_endpoint() -> None:
    stop_calls = 0
    stop_ev = threading.Event()

    def _on_shutdown() -> None:
        nonlocal stop_calls
        stop_calls += 1
        stop_ev.set()

    svc = WebConsoleService(on_shutdown_request=_on_shutdown)
    with LocalTestClient(create_console_router(svc)) as client:
        index_resp = client.get("/")
        assert index_resp.status_code == 200
        html = index_resp.text
        assert 'id="shutdown-service-btn"' in html
        assert 'id="shutdown-modal"' in html

        r1 = client.post("/api/console/shutdown", json={"delaySeconds": 0.02})
        assert r1.status_code == 200
        d1 = r1.json()
        assert d1["ok"] is True
        assert d1["shuttingDown"] is True
        assert d1["alreadyRequested"] is False
        assert d1["waitingForScanSave"] is False

        assert client.get("/api/console/progress").json()["shuttingDown"] is True
        assert stop_ev.wait(timeout=3.0)

        # Idempotent on duplicate shutdown POST
        r2 = client.post("/api/console/shutdown", json={"delaySeconds": 0.0})
        assert r2.status_code == 200
        assert r2.json()["alreadyRequested"] is True
        assert stop_calls == 1


def test_web_console_shutdown_waits_for_active_scan_save() -> None:
    scan_started = threading.Event()
    save_finished = threading.Event()
    shutdown_called = threading.Event()
    order: list[str] = []

    def _slow_scan(job_req: dict[str, Any], update_cb: Any) -> dict[str, Any]:
        cancel_ev = job_req["_cancelEvent"]
        update_cb(0.3, 1, 10, "images", {})
        scan_started.set()
        cancel_ev.wait(timeout=5.0)
        time.sleep(0.05)  # Simulate publishing partial snapshot
        order.append("scan_saved")
        save_finished.set()
        return {"processedCount": 1, "totalCount": 10, "paused": True}

    def _on_shutdown() -> None:
        order.append("server_shutdown")
        shutdown_called.set()

    svc = WebConsoleService(
        WebConsoleConfig(run_scans_inline=False),
        scan_runner=_slow_scan,
        on_shutdown_request=_on_shutdown,
    )
    with LocalTestClient(create_console_router(svc)) as client:
        assert client.post("/api/console/scans", json={"mode": "incremental"}).status_code == 200
        assert scan_started.wait(timeout=3.0)

        resp = client.post("/api/console/shutdown", json={"delaySeconds": 0.01})
        assert resp.status_code == 200
        body = resp.json()
        assert body["waitingForScanSave"] is True
        assert shutdown_called.wait(timeout=5.0)
        assert save_finished.is_set()
        assert order == ["scan_saved", "server_shutdown"]
        assert client.get("/api/console/progress").json()["status"] == "paused"


def test_build_serve_server_graceful_http_shutdown_no_deadlock(tmp_path: Path) -> None:
    stop_event = threading.Event()
    srv = build_serve_server(
        host="127.0.0.1",
        port=0,
        config_path=tmp_path / "console.json",
        base_tmp=tmp_path / "ws",
        backends=_build_full_backends(),
        on_shutdown_request=stop_event.set,
    )
    srv.start()
    try:
        req = urllib.request.Request(
            f"{srv.base_url}/api/console/shutdown",
            data=json.dumps({"delaySeconds": 0.05}).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with urllib.request.urlopen(req, timeout=5.0) as resp:
            payload = json.loads(resp.read().decode("utf-8"))
        assert resp.status == 200
        assert payload["ok"] is True
        assert payload["shuttingDown"] is True
        assert stop_event.wait(timeout=3.0)
    finally:
        srv.stop()

    with pytest.raises(urllib.error.URLError):
        urllib.request.urlopen(f"{srv.base_url}/api/console/progress", timeout=1.0)


def test_lan_http_server_closes_http11_keepalive_connection(tmp_path: Path) -> None:
    import socket

    srv = build_serve_server(
        host="127.0.0.1",
        port=0,
        config_path=tmp_path / "console_ka.json",
        base_tmp=tmp_path / "ws_ka",
        backends=_build_full_backends(),
    )
    srv.start()
    try:
        sock = socket.create_connection(("127.0.0.1", srv.port), timeout=3.0)
        try:
            sock.settimeout(2.0)
            sock.sendall(
                f"GET /api/console/progress HTTP/1.1\r\n"
                f"Host: 127.0.0.1:{srv.port}\r\n"
                f"Connection: keep-alive\r\n\r\n".encode("ascii")
            )
            chunks: list[bytes] = []
            while True:
                data = sock.recv(4096)
                if not data:
                    break
                chunks.append(data)
            raw = b"".join(chunks)
            assert b"HTTP/1.1 200 OK" in raw
            assert b"connection: close" in raw.lower()
        finally:
            sock.close()
    finally:
        srv.stop()


def test_shutdown_marks_lan_upgrade_503_and_supports_force_immediate_exit(tmp_path: Path) -> None:
    from localalbum_scanner.web_app import create_combined_router

    scan_started = threading.Event()
    release_scan = threading.Event()
    shutdown_called = threading.Event()

    def _blocking_scan(job_req: dict[str, Any], update_cb: Any) -> dict[str, Any]:
        update_cb(0.2, 1, 10, "images", {})
        scan_started.set()
        release_scan.wait(timeout=10.0)
        return {"processedCount": 1, "totalCount": 10}

    lan_svc = LanUpgradeService(
        config=LanServerConfig(base_tmp=tmp_path / "ws_force"),
        backends=_build_full_backends(),
    )
    console_svc = WebConsoleService(
        WebConsoleConfig(run_scans_inline=False),
        scan_runner=_blocking_scan,
        on_shutdown_request=shutdown_called.set,
    )
    router = create_combined_router(lan_svc, console_svc)
    try:
        with LocalTestClient(router) as client:
            assert client.post("/api/console/scans", json={"mode": "incremental"}).status_code == 200
            assert scan_started.wait(timeout=3.0)

            r_shut = client.post("/api/console/shutdown", json={"delaySeconds": 0.05})
            assert r_shut.status_code == 200
            assert r_shut.json()["waitingForScanSave"] is True
            assert lan_svc.shutting_down is True

            # New LAN upgrade requests must immediately fail with 503 during shutdown
            r_img = client.post(
                "/api/lan/v1/upgrade/image",
                files={"file": ("a.jpg", b"\xff\xd8\xff\xe0" + b"0" * 32, "image/jpeg")},
            )
            assert r_img.status_code == 503

            # Force shutdown breaks out of blocked scan wait promptly
            t0 = time.monotonic()
            r_force = client.post(
                "/api/console/shutdown",
                json={"force": True, "delaySeconds": 0.02},
            )
            assert r_force.status_code == 200
            assert r_force.json()["forced"] is True
            assert shutdown_called.wait(timeout=1.5)
            assert (time.monotonic() - t0) < 1.5
    finally:
        release_scan.set()


def test_is_port_available_detects_active_listener(tmp_path: Path) -> None:
    import importlib.util

    from localalbum_scanner.lan_server import LanHttpServer, ServiceRouter

    launcher_path = Path(__file__).resolve().parents[2] / "LocalAlbum.py"
    spec = importlib.util.spec_from_file_location("localalbum_launcher_port_test", launcher_path)
    assert spec is not None and spec.loader is not None
    lmod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(lmod)

    srv = LanHttpServer(ServiceRouter(), host="127.0.0.1", port=0)
    srv.start()
    try:
        assert lmod._is_port_available("127.0.0.1", srv.port) is False
        assert lmod._is_port_available("0.0.0.0", srv.port) is False
        shifted = lmod.choose_port("127.0.0.1", srv.port, explicit=False)
        assert shifted != srv.port
    finally:
        srv.stop()


def test_console_static_and_progress_cache_control_headers() -> None:
    svc = WebConsoleService()
    with LocalTestClient(create_console_router(svc)) as client:
        r_idx = client.get("/")
        assert r_idx.status_code == 200
        assert "no-cache" in r_idx.headers.get("cache-control", "").lower()

        r_js = client.get("/static/app.js")
        assert r_js.status_code == 200
        assert "no-cache" in r_js.headers.get("cache-control", "").lower()

        r_prog = client.get("/api/console/progress")
        assert r_prog.status_code == 200
        assert "no-store" in r_prog.headers.get("cache-control", "").lower()


def test_lan_concurrent_offset_chunk_writes_and_null_session_id_400(tmp_path: Path) -> None:
    ws_tmp = tmp_path / "ws_concurrent"
    ws_tmp.mkdir()
    service = LanUpgradeService(
        config=LanServerConfig(base_tmp=ws_tmp),
        backends=_build_full_backends(),
    )

    with LocalTestClient(create_lan_router(service)) as client:
        # Null, non-string, and blank sessionId return HTTP 400 (never 404 "None")
        for bad_body in (
            {"sessionId": None},
            {"sessionId": 12345},
            {"sessionId": ""},
            {"sessionId": "   "},
        ):
            resp = client.post("/api/lan/v1/upgrade/video/process", json=bad_body)
            assert resp.status_code == 400

        # Blank multipart sessionId on upload also returns HTTP 400
        bad_up = client.post(
            "/api/lan/v1/upgrade/video/upload",
            files={"file": ("clip.mp4", b"abc", "video/mp4")},
            data={"sessionId": "   ", "chunkIndex": "0"},
        )
        assert bad_up.status_code == 400

    # Concurrent offset writes across 8 threads assemble exact video bytes without race/truncation
    video_bytes = _make_synthetic_video_bytes(tmp_path)
    num_chunks = 8
    chunk_size = (len(video_bytes) + num_chunks - 1) // num_chunks
    sid = "concurrent-offset-1"

    init_res = service.upload_video_chunk(
        sid,
        video_bytes[:chunk_size],
        chunk_index=0,
        offset=0,
        filename="concurrent.mp4",
    )
    assert init_res["sessionId"] == sid

    barrier = threading.Barrier(num_chunks - 1)
    errors: list[BaseException] = []

    def _upload_slice(idx: int) -> None:
        start = idx * chunk_size
        end = min(len(video_bytes), start + chunk_size)
        try:
            barrier.wait(timeout=5.0)
            service.upload_video_chunk(
                sid,
                video_bytes[start:end],
                chunk_index=idx,
                offset=start,
                is_last=(idx == num_chunks - 1),
                filename="concurrent.mp4",
            )
        except BaseException as exc:  # pragma: no cover
            errors.append(exc)

    threads = [threading.Thread(target=_upload_slice, args=(i,)) for i in range(1, num_chunks)]
    for t in threads:
        t.start()
    for t in threads:
        t.join(timeout=10.0)
    assert errors == []

    sess = service.tracker.get_session(sid)
    assert sess is not None
    assert (sess.path / "upload.bin").read_bytes() == video_bytes

    proc_out = service.process_video_session(sid)
    assert proc_out["syncTier"] == "PC_HIGH"
    assert len(proc_out["segmentEmbeddings"]) >= 1
    assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_logging_guard_redacts_smb_uri_with_port_and_spaces() -> None:
    msg = sanitize_text("scanning smb://nas:445/share/My Photos/IMG 0001.jpg done")
    assert msg == "scanning [PATH_REDACTED] done"
    assert "Photos/IMG" not in msg
    assert "nas:445" not in msg


def test_logging_guard_redacts_smb_uri_with_spaces_ipv6_and_userinfo() -> None:
    for uri in (
        "smb://[fe80::1]:445/share/My Photos/IMG 0001.jpg",
        "smb://[2001:db8::1]/share/My Photos/IMG 0001.jpg",
        "smb://alice:s3cr3t@nas:445/share/My Photos/IMG 0001.jpg",
        "smb://alice@nas/share/My Photos/IMG 0001.jpg",
    ):
        msg = sanitize_text(f"scanning {uri} done")
        assert msg == "scanning [PATH_REDACTED] done", f"Failed to redact {uri!r}: {msg!r}"
        assert "Photos/IMG" not in msg
        assert "s3cr3t" not in msg


def test_compact_then_scan_preserves_lww_state_and_face_merge_chains(tmp_path: Path) -> None:
    ws_tmp = tmp_path / "ws_scan_lww"
    ws_tmp.mkdir()
    lib_root = tmp_path / "lww_lib"
    lib_root.mkdir()
    (lib_root / "img1.png").write_bytes(_make_png_bytes())

    transport = LocalFsTransport(lib_root)
    backends = _build_full_backends()
    run_scan_command(lib_root, mode="full", backends=backends, base_tmp=ws_tmp)

    payload0, _ = Compactor(transport).load_current_snapshot()
    ext_img = payload0.media[0]["filePath"]
    SnapshotWriter(transport).publish_atomic(
        SnapshotPayload(
            library_id=payload0.library_id,
            media=payload0.media,
            faces=payload0.faces,
            embeddings=payload0.embeddings,
            fts=payload0.fts,
            analysis_state=payload0.analysis_state,
            face_cluster_meta=[
                {"clusterUuid": "clu-src", "personName": "One", "status": "ACTIVE"},
                {"clusterUuid": "clu-tgt", "personName": None, "status": "ACTIVE"},
            ],
            custom_albums=[{"albumUuid": "alb-1", "name": "Trip", "isDeleted": False}],
            custom_album_media=[{"albumUuid": "alb-1", "filePath": ext_img, "addedAtMs": 50}],
            spaces=payload0.spaces,
        ),
        task_id="seed-clusters",
    )

    # Compaction 1: merge clu-src -> clu-tgt and remove img1 from alb-1
    ops_1 = [
        DeltaOp("op1", "d1", 500, "FACE_MERGE", {"sourceClusterUuid": "clu-src", "targetClusterUuid": "clu-tgt"}),
        DeltaOp("op2", "d1", 500, "ALBUM_MEMBER_REMOVE", {"albumUuid": "alb-1", "filePath": ext_img}),
    ]
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/d1.ndjson",
        "".join(o.to_json() + "\n" for o in ops_1).encode("utf-8"),
    )
    Compactor(transport).compact_and_publish(task_id="c1")

    # PC incremental scan publishes a new snapshot version and MUST carry forward lww_clocks.json
    run_scan_command(lib_root, mode="incremental", backends=backends, base_tmp=ws_tmp)
    _, manifest_after_scan = Compactor(transport).load_current_snapshot()
    assert manifest_after_scan is not None
    assert transport.exists(f"{manifest_after_scan.snapshotDir}/lww_clocks.json")

    # Compaction 2: post-scan edit on merged-away clu-src + delayed stale ALBUM_MEMBER_ADD
    ops_2 = [
        DeltaOp("op3", "d2", 600, "PERSON_NAME_SET", {"clusterUuid": "clu-src", "personName": "EditedAfterScan"}),
        DeltaOp("op4", "d2", 100, "ALBUM_MEMBER_ADD", {"albumUuid": "alb-1", "filePath": ext_img}),
    ]
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/d2.ndjson",
        "".join(o.to_json() + "\n" for o in ops_2).encode("utf-8"),
    )
    res2 = Compactor(transport).compact_and_publish(task_id="c2")
    metas = {m["clusterUuid"]: m for m in res2.payload.face_cluster_meta}
    assert metas["clu-tgt"]["personName"] == "EditedAfterScan"
    assert metas["clu-src"]["status"] == "HIDDEN"
    assert metas["clu-src"].get("personName") != "EditedAfterScan"
    assert res2.payload.custom_album_media == []
    assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_full_scan_respects_removed_and_reassigned_faces_across_snapshots(tmp_path: Path) -> None:
    ws_tmp = tmp_path / "ws_face_ops"
    ws_tmp.mkdir()
    lib_root = tmp_path / "face_ops_lib"
    lib_root.mkdir()
    (lib_root / "photo.png").write_bytes(_make_png_bytes((320, 240)))
    (lib_root / "clip.mp4").write_bytes(_make_synthetic_video_bytes(tmp_path))

    backends = _build_full_backends()
    run_scan_command(lib_root, mode="full", backends=backends, base_tmp=ws_tmp)

    transport = LocalFsTransport(lib_root)
    payload1, _ = Compactor(transport).load_current_snapshot()
    assert len(payload1.faces) == 2
    img_face = next(f for f in payload1.faces if f["filePath"].endswith("/photo.png"))
    vid_face = next(f for f in payload1.faces if f["filePath"].endswith("/clip.mp4"))

    # Mobile removes image face, creates/names clu-target, and reassigns video face to clu-target
    ops = [
        DeltaOp("op-name", "phoneA", 100, "PERSON_NAME_SET", {"clusterUuid": "clu-target", "personName": "Bob"}),
        DeltaOp("op-rem", "phoneA", 200, "FACE_REMOVE_OR_REASSIGN", {"faceKey": img_face["faceKey"], "action": "REMOVE"}),
        DeltaOp(
            "op-reas",
            "phoneA",
            210,
            "FACE_REMOVE_OR_REASSIGN",
            {"faceKey": vid_face["faceKey"], "action": "REASSIGN", "targetClusterUuid": "clu-target"},
        ),
    ]
    transport.write_bytes_atomic(
        f"{DELTAS_DIR_REL}/phoneA.ndjson",
        "".join(o.to_json() + "\n" for o in ops).encode("utf-8"),
    )

    # Full scan 1 (compacts deltas in-flight and re-runs face detection on both image and video)
    run_scan_command(lib_root, mode="full", backends=backends, base_tmp=ws_tmp)
    payload2, manifest2 = Compactor(transport).load_current_snapshot()
    assert manifest2 is not None
    assert transport.exists(f"{manifest2.snapshotDir}/lww_clocks.json")
    assert [f["faceKey"] for f in payload2.faces] == [vid_face["faceKey"]]
    assert payload2.faces[0]["clusterUuid"] == "clu-target"
    assert payload2.faces[0]["personName"] == "Bob"

    # Full scan 2 (cross-snapshot, no new deltas) must still suppress removed face & preserve reassignment
    run_scan_command(lib_root, mode="full", backends=backends, base_tmp=ws_tmp)
    payload3, _ = Compactor(transport).load_current_snapshot()
    assert [f["faceKey"] for f in payload3.faces] == [vid_face["faceKey"]]
    assert payload3.faces[0]["clusterUuid"] == "clu-target"
    assert payload3.faces[0]["personName"] == "Bob"
    assert list(ws_tmp.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_logging_guard_redacts_ipv6_zone_ids_and_non_media_ipv6_uris() -> None:
    for uri in (
        "smb://[fe80::1%eth0]:445/share/My Photos/IMG 0001.jpg",
        "smb://alice:s3cr3t@[fe80::1%eth0]:445/share/My Photos/IMG 0001.jpg",
        "smb://[fe80::1]:445/share/MyFolder/",
        "smb://alice:s3cr3t@[fe80::1%eth0]:445/share/MyFolder/",
        "smb://[fe80::1%wlan0]/share/docs/",
    ):
        msg = sanitize_text(f"scanning {uri} done")
        assert msg == "scanning [PATH_REDACTED] done", f"Failed to redact {uri!r}: {msg!r}"
        assert "fe80::1" not in msg
        assert "s3cr3t" not in msg
        assert "MyFolder" not in msg

    assert sanitize_text("aspect ratio 16/9 and 4/3") == "aspect ratio 16/9 and 4/3"
    assert sanitize_text("GET /api/console/scans 200 OK") == "GET /api/console/scans 200 OK"


def test_console_scan_settings_presets_persistence_and_graceful_pause_resume(
    tmp_path: Path,
) -> None:
    import time
    import urllib.error
    from urllib.request import Request as UrlReq, urlopen

    from localalbum_scanner.cli import build_serve_server
    from localalbum_scanner.web_app import WebConsoleConfig, WebConsoleService, create_console_http_server

    cfg_path = tmp_path / "console_cfg.json"
    svc = WebConsoleService(config=WebConsoleConfig(config_path=cfg_path))
    server = create_console_http_server(svc, host="127.0.0.1", port=0)
    server.start()
    try:
        base = server.base_url
        with urlopen(f"{base}/api/console/scan-settings", timeout=5) as resp:
            initial = json.loads(resp.read().decode("utf-8"))
        assert initial["preset"] == "balanced"
        assert initial["embeddingCodec"] == "sq8-v1"
        assert {"fast", "balanced", "deep"} == set(initial["presets"].keys())

        # Apply deep preset + custom override
        put_req = UrlReq(
            f"{base}/api/console/scan-settings",
            data=json.dumps({"preset": "deep", "applyPreset": True, "decodeWorkers": 5}).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="PUT",
        )
        with urlopen(put_req, timeout=5) as resp:
            updated = json.loads(resp.read().decode("utf-8"))
        assert updated["preset"] == "deep"
        assert updated["videoMaxFrames"] == 24
        assert updated["decodeWorkers"] == 5

        # Invalid value -> 400
        bad_req = UrlReq(
            f"{base}/api/console/scan-settings",
            data=json.dumps({"decodeWorkers": 99}).encode("utf-8"),
            headers={"Content-Type": "application/json"},
            method="PUT",
        )
        with pytest.raises(urllib.error.HTTPError) as exc_info:
            urlopen(bad_req, timeout=5)
        assert exc_info.value.code == 400
    finally:
        server.stop()

    # Reload from config.json and verify persistence
    svc_reloaded = WebConsoleService(config=WebConsoleConfig(config_path=cfg_path))
    reloaded = svc_reloaded.get_scan_settings()
    assert reloaded["preset"] == "deep"
    assert reloaded["videoMaxFrames"] == 24
    assert reloaded["decodeWorkers"] == 5

    # End-to-end graceful pause & incremental resume via build_serve_server
    from typing import Sequence
    from localalbum_scanner.transport import LocalFsTransport

    lib_root = tmp_path / "lib"
    (lib_root / "2026").mkdir(parents=True, exist_ok=True)
    for i in range(4):
        (lib_root / f"2026/IMG_{i:02d}.png").write_bytes(_make_png_bytes((96, 96)))

    pause_gate = threading.Event()

    class _SlowSemanticBackend:
        provider_id = "local:clip"
        model_id = "slow-clip"
        model_version = 1
        embedding_dim = 4

        def embed_images(self, image_paths: Sequence[Path]) -> list[list[float]]:
            pause_gate.set()
            time.sleep(0.18)
            return [[0.5, 0.5, 0.5, 0.5] for _ in image_paths]

    srv2 = build_serve_server(
        host="127.0.0.1",
        port=0,
        device="cpu",
        config_path=tmp_path / "srv2_cfg.json",
        backends=PipelineBackends(semantic=_SlowSemanticBackend()),
        auto_load_models=False,
    )
    srv2.start()
    try:
        base2 = srv2.base_url
        with urlopen(
            UrlReq(
                f"{base2}/api/console/libraries",
                data=json.dumps({"path": str(lib_root), "alias": "PauseLib"}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            ),
            timeout=5,
        ) as resp:
            assert resp.status == 200

        with urlopen(
            UrlReq(
                f"{base2}/api/console/scan-settings",
                data=json.dumps({"imageBatchSize": 1}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="PUT",
            ),
            timeout=5,
        ) as resp:
            assert resp.status == 200

        with urlopen(
            UrlReq(
                f"{base2}/api/console/scans",
                data=json.dumps({"mode": "full"}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            ),
            timeout=5,
        ) as resp:
            assert resp.status == 200

        assert pause_gate.wait(timeout=5.0)
        with urlopen(
            UrlReq(
                f"{base2}/api/console/scans/stop",
                data=b"{}",
                headers={"Content-Type": "application/json"},
                method="POST",
            ),
            timeout=5,
        ) as resp:
            stop_data = json.loads(resp.read().decode("utf-8"))
        assert stop_data["pauseRequested"] is True or stop_data["status"] == "paused"

        deadline = time.monotonic() + 10.0
        final_prog: dict[str, Any] = {}
        while time.monotonic() < deadline:
            with urlopen(f"{base2}/api/console/progress", timeout=5) as resp:
                final_prog = json.loads(resp.read().decode("utf-8"))
            if not final_prog["running"]:
                break
            time.sleep(0.05)

        assert final_prog["status"] == "paused"
        payload_mid, manifest_mid = Compactor(LocalFsTransport(lib_root)).load_current_snapshot()
        assert manifest_mid is not None
        assert 1 <= len(payload_mid.embeddings) < 4

        # Subsequent incremental scan finishes remaining items cleanly
        with urlopen(
            UrlReq(
                f"{base2}/api/console/scans",
                data=json.dumps({"mode": "incremental"}).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="POST",
            ),
            timeout=5,
        ) as resp:
            assert resp.status == 200

        deadline2 = time.monotonic() + 10.0
        while time.monotonic() < deadline2:
            with urlopen(f"{base2}/api/console/progress", timeout=5) as resp:
                done_prog = json.loads(resp.read().decode("utf-8"))
            if not done_prog["running"]:
                break
            time.sleep(0.05)

        assert done_prog["status"] == "completed"
        assert done_prog["progress"] == 1.0
        payload_end, _ = Compactor(LocalFsTransport(lib_root)).load_current_snapshot()
        assert len(payload_end.embeddings) == 4
    finally:
        srv2.stop()


def test_fast_preset_video_ocr_off_preserves_existing_video_ocr_text(tmp_path: Path) -> None:
    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.pipeline import ScanTuningConfig
    from localalbum_scanner.snapshot_writer import SnapshotPayload, SnapshotWriter
    from localalbum_scanner.transport import LocalFsTransport
    from localalbum_scanner.protocol import (
        HEAD_FINGERPRINT_WINDOW_BYTES,
        compute_fingerprint_head,
        compute_media_key,
        to_external_path,
    )

    lib_root = tmp_path / "lib_vid_ocr"
    lib_root.mkdir()
    vid_bytes = _make_synthetic_video_bytes(tmp_path)
    vid_path = lib_root / "clip.mp4"
    vid_path.write_bytes(vid_bytes)

    transport = LocalFsTransport(lib_root)
    from localalbum_scanner.cli import _ensure_library_metadata

    meta = _ensure_library_metadata(transport, lib_root)
    mk = compute_media_key(
        meta.libraryId,
        "clip.mp4",
        len(vid_bytes),
        compute_fingerprint_head(vid_bytes[:HEAD_FINGERPRINT_WINDOW_BYTES]),
    )
    ext_path = to_external_path(meta.libraryId, "clip.mp4")
    SnapshotWriter(transport).publish_atomic(
        SnapshotPayload(
            library_id=meta.libraryId,
            media=[
                {
                    "filePath": ext_path,
                    "fileName": "clip.mp4",
                    "mediaType": "VIDEO",
                    "mediaKey": mk,
                    "libraryId": meta.libraryId,
                    "relativePath": "clip.mp4",
                    "fileSize": len(vid_bytes),
                    "fingerprintHead": compute_fingerprint_head(vid_bytes[:HEAD_FINGERPRINT_WINDOW_BYTES]),
                    "modifiedAtMs": int(vid_path.stat().st_mtime * 1000),
                    "syncTier": "PC_HIGH",
                    "ocrText": "RESCUED_SUBTITLE",
                }
            ],
        )
    )

    backends = _build_full_backends()
    run_scan_command(
        lib_root,
        mode="incremental",
        backends=backends,
        tuning=ScanTuningConfig.from_preset("fast"),
        base_tmp=tmp_path / "ws",
    )
    payload_after, _ = Compactor(transport).load_current_snapshot()
    vid_row = next(r for r in payload_after.media if r["relativePath"] == "clip.mp4")
    assert vid_row.get("ocrText") == "RESCUED_SUBTITLE"


def test_incremental_skip_does_not_publish_checkpoints(tmp_path: Path) -> None:
    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.pipeline import BatchConfig, ScanTuningConfig

    lib_root = tmp_path / "lib_skip_chk"
    (lib_root / "2026").mkdir(parents=True, exist_ok=True)
    for i in range(4):
        (lib_root / f"2026/IMG_{i:02d}.png").write_bytes(_make_png_bytes((64, 64)))

    backends = _build_full_backends()
    run_scan_command(
        lib_root,
        mode="full",
        backends=backends,
        tuning=ScanTuningConfig.from_preset("balanced"),
        base_tmp=tmp_path / "ws1",
    )

    chk_tuning = ScanTuningConfig.from_dict({"preset": "balanced", "checkpointInterval": 1})
    summary = run_scan_command(
        lib_root,
        mode="incremental",
        backends=backends,
        batch_config=BatchConfig(device="cpu", batch_size=2, ocr_batch_size=2),
        tuning=chk_tuning,
        base_tmp=tmp_path / "ws2",
    )
    assert summary["checkpointsPublished"] == 0


def test_scan_settings_persists_all_custom_tuning_groups(tmp_path: Path) -> None:
    from urllib.request import Request as UrlReq, urlopen
    import urllib.error
    from localalbum_scanner.web_app import WebConsoleConfig, WebConsoleService, create_console_http_server

    cfg_path = tmp_path / "custom_tuning_cfg.json"
    svc = WebConsoleService(config=WebConsoleConfig(config_path=cfg_path))
    server = create_console_http_server(svc, host="127.0.0.1", port=0)
    server.start()
    custom_payload = {
        "preset": "custom",
        "videoIntervalSeconds": 6.5,
        "videoSceneThreshold": 0.45,
        "videoTimeoutSeconds": 240,
        "faceConfThreshold": 0.62,
        "maxFacesPerImage": 12,
        "faceDedupCosine": 0.75,
        "tagGeneralThreshold": 0.40,
        "tagCharacterThreshold": 0.88,
        "maxTags": 30,
        "includeRatingTags": True,
        "ocrMinConfidence": 0.55,
        "ocrMaxRegions": 72,
        "vadThreshold": 0.65,
        "vadMinSpeechMs": 300,
        "generateThumbnails": False,
        "thumbGridQuality": 76,
        "thumbPreviewQuality": 90,
        "thumbFaceQuality": 91,
        "keepPreviousSnapshots": 3,
        "maxShardMb": 96,
        "rgbCacheMaxMb": 768,
        "decodeMaxDim": 2560,
    }
    try:
        base = server.base_url
        with urlopen(
            UrlReq(
                f"{base}/api/console/scan-settings",
                data=json.dumps(custom_payload).encode("utf-8"),
                headers={"Content-Type": "application/json"},
                method="PUT",
            ),
            timeout=5,
        ) as resp:
            updated = json.loads(resp.read().decode("utf-8"))
        for k, v in custom_payload.items():
            assert updated[k] == v

        with pytest.raises(urllib.error.HTTPError) as exc_info:
            urlopen(
                UrlReq(
                    f"{base}/api/console/scan-settings",
                    data=json.dumps({"thumbGridQuality": 15}).encode("utf-8"),
                    headers={"Content-Type": "application/json"},
                    method="PUT",
                ),
                timeout=5,
            )
        assert exc_info.value.code == 400
    finally:
        server.stop()

    reloaded = WebConsoleService(config=WebConsoleConfig(config_path=cfg_path)).get_scan_settings()
    for k, v in custom_payload.items():
        assert reloaded[k] == v


def test_run_scan_command_video_micro_batch_and_error_isolation(
    tmp_path: Path,
    monkeypatch: pytest.MonkeyPatch,
) -> None:
    from localalbum_scanner.cli import run_scan_command
    from localalbum_scanner.compactor import Compactor
    from localalbum_scanner.pipeline import BatchConfig, ScanTuningConfig
    from localalbum_scanner.transport import LocalFsTransport
    from localalbum_scanner.video_pipeline import ExtractedKeyframe, PreparedVideoInputs, VideoProbeInfo

    lib_root = tmp_path / "lib_vid_batch"
    (lib_root / "2026").mkdir(parents=True, exist_ok=True)
    for idx in range(3):
        (lib_root / f"2026/CLIP_{idx}.mp4").write_bytes(f"video_{idx}".encode("utf-8"))

    def fake_prepare_video_inputs(video_path: Path | str, workspace: Path | str, **_kw: Any) -> PreparedVideoInputs:
        src = Path(video_path)
        if src.name == "CLIP_1.mp4":
            raise RuntimeError("corrupt moov atom")
        wd = Path(workspace) / f"fake_{src.stem}"
        wd.mkdir(parents=True, exist_ok=True)
        kfs: list[ExtractedKeyframe] = []
        for i in range(2):
            fp = wd / f"kf_{i}.jpg"
            fp.write_bytes(_make_png_bytes((64, 64)))
            kfs.append(ExtractedKeyframe(path=fp, timestamp_ms=i * 1000, frame_index=i))
        return PreparedVideoInputs(
            src_video=src,
            work_dir=wd,
            probe=VideoProbeInfo(duration_ms=2000, has_audio=False, width=64, height=64, fps=30.0),
            keyframes=kfs,
            sharpness_scores=[10.0, 12.0],
        )

    monkeypatch.setattr("localalbum_scanner.cli.prepare_video_inputs", fake_prepare_video_inputs)

    backends = _build_full_backends()
    summary = run_scan_command(
        lib_root,
        mode="full",
        backends=backends,
        batch_config=BatchConfig(device="cuda", batch_size=32, ocr_batch_size=16),
        tuning=ScanTuningConfig.from_preset("balanced"),
        base_tmp=tmp_path / "ws",
    )
    assert summary["processedCount"] == 2
    assert summary["videoFailed"] == 1
    assert any(
        f.get("stage") == "video:prepare" and "corrupt moov atom" in str(f.get("error") or "")
        for f in summary["recentFailures"]
    )

    payload, _ = Compactor(LocalFsTransport(lib_root)).load_current_snapshot()
    by_rel = {r["relativePath"]: r for r in payload.media}
    assert by_rel["2026/CLIP_0.mp4"].get("syncTier") == "PC_HIGH"
    assert by_rel["2026/CLIP_2.mp4"].get("syncTier") == "PC_HIGH"


def test_web_static_exposes_text_companion_download_button() -> None:
    static_dir = Path(__file__).resolve().parents[1] / "web" / "static"
    index_html = (static_dir / "index.html").read_text(encoding="utf-8")
    app_js = (static_dir / "app.js").read_text(encoding="utf-8")
    styles_css = (static_dir / "styles.css").read_text(encoding="utf-8")

    assert 'id="text-companion-download-row"' in index_html
    assert 'id="download-text-companion-btn"' in index_html
    assert ".companion-dl-row" in styles_css
    assert "download-text-companion-btn" in app_js
    assert "/api/lan/v1/models/${encodeURIComponent(semLoaded.spaceId)}/text_package.zip" in app_js






