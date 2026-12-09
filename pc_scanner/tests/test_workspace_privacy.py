from __future__ import annotations

import logging
import os
import stat
import threading
import time

import pytest

from localalbum_scanner.logging_guard import (
    PrivacyLogFilter,
    install_privacy_log_filter,
    sanitize_text,
)
from localalbum_scanner.workspace import (
    LOCALALBUM_SESSION_PREFIX,
    SessionWorkspace,
    UploadSessionTracker,
    sweep_orphaned_session_workspaces,
)


def test_session_workspace_cleans_on_success_exception_and_startup_sweep(tmp_path) -> None:
    orphan = tmp_path / f"{LOCALALBUM_SESSION_PREFIX}deadbeef"
    (orphan / "video.mp4").parent.mkdir(parents=True)
    (orphan / "video.mp4").write_bytes(b"secret")

    active_keep = tmp_path / f"{LOCALALBUM_SESSION_PREFIX}keepme"
    active_keep.mkdir()
    assert sweep_orphaned_session_workspaces(tmp_path, exclude={active_keep}) == 1
    assert not orphan.exists()
    assert active_keep.exists()
    assert sweep_orphaned_session_workspaces(tmp_path) == 1
    assert not active_keep.exists()

    with SessionWorkspace(base_tmp=tmp_path) as ws:
        assert ws.exists()
        assert ws.name.startswith(LOCALALBUM_SESSION_PREFIX)
        assert stat.S_IMODE(ws.stat().st_mode) == 0o700
        (ws / "thumb.webp").write_bytes(b"abc")
    assert list(tmp_path.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []

    with pytest.raises(RuntimeError):
        with SessionWorkspace(base_tmp=tmp_path) as ws:
            (ws / "frame.jpg").write_bytes(b"123")
            assert ws.exists()
            raise RuntimeError("boom")
    assert list(tmp_path.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_session_workspace_removes_readonly_files_and_dirs(tmp_path) -> None:
    with SessionWorkspace(base_tmp=tmp_path) as ws:
        ro_dir = ws / "readonly_dir"
        ro_dir.mkdir()
        ro_file = ro_dir / "locked.mp4"
        ro_file.write_bytes(b"locked-video")
        os.chmod(ro_file, stat.S_IRUSR)
        os.chmod(ro_dir, stat.S_IRUSR | stat.S_IXUSR)
        try:
            yielded = ws
            assert yielded.exists()
        except Exception:
            os.chmod(ro_dir, stat.S_IRWXU)
            raise
    assert list(tmp_path.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_upload_session_tracker_reaps_expired_ttl_without_sleep(tmp_path) -> None:
    clock = [1_000_000]
    tracker = UploadSessionTracker(
        base_tmp=tmp_path,
        default_ttl_seconds=120.0,
        now_ms_fn=lambda: clock[0],
    )
    s1 = tracker.create_session("sess-1")
    s2 = tracker.create_session("sess-2")
    (s1.path / "chunk_0.bin").write_bytes(b"part1")
    (s2.path / "chunk_0.bin").write_bytes(b"part2")

    clock[0] += 90_000
    assert tracker.touch("sess-1") is True
    assert tracker.reap_expired() == []

    # Now s2 is 125s idle (> 120s), s1 is 35s idle
    clock[0] += 35_000
    expired = tracker.reap_expired()
    assert expired == ["sess-2"]
    assert not s2.path.exists()
    assert s1.path.exists()

    assert tracker.close_all() == 1
    assert not s1.path.exists()
    assert list(tmp_path.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_privacy_log_filter_redacts_paths_filenames_and_ocr() -> None:
    flt = PrivacyLogFilter()
    rec = logging.LogRecord(
        "test",
        logging.INFO,
        "",
        0,
        "scanning /mnt/t7/Family/img_01.jpg ocrText=Passport123",
        (),
        None,
    )
    assert flt.filter(rec)
    msg = rec.getMessage()
    assert "/mnt/t7" not in msg and "img_01.jpg" not in msg and "Passport123" not in msg


def test_privacy_log_filter_redacts_args_dicts_vlm_person_smb_and_deltas() -> None:
    flt = PrivacyLogFilter()

    # Tuple args with paths and filenames
    rec_args = logging.LogRecord(
        "test",
        logging.INFO,
        "",
        0,
        "processing %s file=%s uri=%s win=%s unc=%s delta=%s",
        (
            "/Users/alice/Pictures/vacation.heic",
            "DSC00123.JPG",
            "ext://lib-1/2026/DCIM/clip.mp4",
            r"C:\Users\Alice\Videos\family.mov",
            r"\\192.168.8.1\t7\secret.png",
            ".localalbum/deltas/phone-a.ndjson",
        ),
        None,
    )
    assert flt.filter(rec_args)
    rendered = rec_args.getMessage()
    for secret in (
        "vacation.heic",
        "DSC00123.JPG",
        "ext://lib-1",
        "clip.mp4",
        "family.mov",
        "192.168.8.1",
        "secret.png",
        "phone-a.ndjson",
    ):
        assert secret not in rendered

    # Format string with ocrText=%s
    rec_fmt = logging.LogRecord(
        "test",
        logging.INFO,
        "",
        0,
        'ocrText=%s vlmSummary="Beach sunset with Bob" personName="Bob" smbPassword=supersecret payload={"fileName":"a.jpg"}',
        ("TopSecretDoc",),
        None,
    )
    assert flt.filter(rec_fmt)
    rendered_fmt = rec_fmt.getMessage()
    for secret in ("TopSecretDoc", "Beach sunset", "Bob", "supersecret", "a.jpg"):
        assert secret not in rendered_fmt

    # Dict args
    rec_dict = logging.LogRecord(
        "test",
        logging.INFO,
        "",
        0,
        "person=%(personName)s tags=%(identityTags)s labels=%(aiLabels)s stage=%(stage)s",
        {"personName": "Alice", "identityTags": ["Mom", "Family"], "aiLabels": ["beach"], "stage": "face"},
        None,
    )
    assert flt.filter(rec_dict)
    rendered_dict = rec_dict.getMessage()
    assert "Alice" not in rendered_dict
    assert "Mom" not in rendered_dict
    assert "beach" not in rendered_dict
    assert "stage=face" in rendered_dict

    # exc_text & operational telemetry preservation
    rec_exc = logging.LogRecord(
        "test",
        logging.ERROR,
        "",
        0,
        "stage=semantic batch=32 duration_ms=145",
        (),
        None,
    )
    rec_exc.exc_text = 'FileNotFoundError: /mnt/t7/Private/secret.jpg deltas/dev1.ndjson'
    assert flt.filter(rec_exc)
    assert "stage=semantic batch=32 duration_ms=145" in rec_exc.getMessage()
    assert "/mnt/t7" not in rec_exc.exc_text
    assert "secret.jpg" not in rec_exc.exc_text
    assert "dev1.ndjson" not in rec_exc.exc_text

    # Child logger propagation via handler attachment
    root_logger = logging.getLogger("localalbum_test_privacy_root")
    root_logger.handlers.clear()
    root_logger.setLevel(logging.INFO)
    root_logger.propagate = False
    records: list[str] = []

    class CaptureHandler(logging.Handler):
        def emit(self, record: logging.LogRecord) -> None:
            records.append(self.format(record))

    handler = CaptureHandler()
    root_logger.addHandler(handler)
    install_privacy_log_filter(root_logger)
    install_privacy_log_filter(root_logger)  # idempotent
    assert sum(isinstance(f, PrivacyLogFilter) for f in handler.filters) == 1

    child_logger = logging.getLogger("localalbum_test_privacy_root.child")
    child_logger.info("upload smb://router/share/holiday.mp4 asrText='hello world'")
    assert len(records) == 1
    assert "holiday.mp4" not in records[0]
    assert "hello world" not in records[0]
    assert sanitize_text("status=ok count=42") == "status=ok count=42"


def test_session_workspace_removes_0000_dirs_and_nested_symlinks_safely(tmp_path) -> None:
    outside_dir = tmp_path / "outside_dir"
    outside_dir.mkdir()
    outside_file = outside_dir / "keep.txt"
    outside_file.write_text("do-not-delete", encoding="utf-8")

    ws_base = tmp_path / "ws_base"
    ws_base.mkdir()

    # 1. Nested 0o000 directory containing 0o444 file, nested 0o000 dir, and external symlinks
    with SessionWorkspace(base_tmp=ws_base) as ws:
        d0 = ws / "d_0000"
        d0.mkdir()
        sub = d0 / "nested_0000"
        sub.mkdir()
        locked_file = sub / "secret.mp4"
        locked_file.write_bytes(b"video")
        (d0 / "sym_dir").symlink_to(outside_dir)
        (d0 / "sym_file").symlink_to(outside_file)
        os.chmod(locked_file, 0o444)
        os.chmod(sub, 0o000)
        os.chmod(d0, 0o000)

        # Also a 0o444 parent dir containing a subdir and 0o444 file
        d444 = ws / "d_0444"
        d444.mkdir()
        (d444 / "inner").mkdir()
        (d444 / "inner" / "a.jpg").write_bytes(b"img")
        os.chmod(d444 / "inner" / "a.jpg", 0o444)
        os.chmod(d444 / "inner", 0o000)
        os.chmod(d444, 0o444)

    assert list(ws_base.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []
    assert outside_dir.exists()
    assert outside_file.read_text(encoding="utf-8") == "do-not-delete"

    # 2. Workspace root itself chmodded to 0o000
    with SessionWorkspace(base_tmp=ws_base) as ws:
        (ws / "inner.bin").write_bytes(b"123")
        os.chmod(ws, 0o000)
    assert list(ws_base.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_session_workspace_and_tracker_reject_traversal_session_ids(tmp_path) -> None:
    tracker = UploadSessionTracker(base_tmp=tmp_path)
    bad_ids = ["", "   ", ".", "..", "../evil", "a/b", "a\\b", "sess\x00", "sess name"]
    for bad_id in bad_ids:
        with pytest.raises(ValueError):
            SessionWorkspace(base_tmp=tmp_path, session_id=bad_id)
        with pytest.raises(ValueError):
            tracker.create_session(session_id=bad_id)

    sess = tracker.create_session(session_id="valid_Sess-01")
    assert sess.path.exists()
    assert tracker.close_session("valid_Sess-01") is True
    assert not sess.path.exists()


def test_upload_session_tracker_deterministic_id_reuse_race(tmp_path, monkeypatch) -> None:
    tracker = UploadSessionTracker(base_tmp=tmp_path)
    s1 = tracker.create_session("shared-id")
    cleanup_entered = threading.Event()
    allow_cleanup_finish = threading.Event()
    orig_cleanup = s1.workspace.cleanup

    def delayed_cleanup() -> None:
        cleanup_entered.set()
        allow_cleanup_finish.wait(timeout=5.0)
        orig_cleanup()

    monkeypatch.setattr(s1.workspace, "cleanup", delayed_cleanup)

    recreated: list[str] = []
    errors: list[BaseException] = []

    def closer() -> None:
        try:
            assert tracker.close_session("shared-id") is True
        except BaseException as exc:  # pragma: no cover - test assertion
            errors.append(exc)

    def recreator() -> None:
        try:
            assert cleanup_entered.wait(timeout=5.0)
            s2 = tracker.create_session("shared-id")
            assert s2.path.exists()
            recreated.append(s2.session_id)
        except BaseException as exc:  # pragma: no cover - test assertion
            errors.append(exc)

    t_close = threading.Thread(target=closer)
    t_recreate = threading.Thread(target=recreator)
    t_close.start()
    t_recreate.start()

    assert cleanup_entered.wait(timeout=5.0)
    time.sleep(0.02)
    assert recreated == []  # create_session must wait until cleanup completes
    allow_cleanup_finish.set()

    t_close.join(timeout=5.0)
    t_recreate.join(timeout=5.0)
    assert errors == []
    assert recreated == ["shared-id"]
    current = tracker.get_session("shared-id")
    assert current is not None and current.path.exists()
    assert tracker.close_all() == 1
    assert list(tmp_path.glob(f"{LOCALALBUM_SESSION_PREFIX}*")) == []


def test_privacy_log_filter_redacts_non_ascii_relpaths_cjk_boundaries_and_nested_json() -> None:
    # 1. Non-ASCII relative paths must not leak parent directory names
    out1 = sanitize_text("假期/IMG_0001.jpg")
    assert "假期" not in out1 and "IMG_0001.jpg" not in out1
    assert out1 == "[PATH_REDACTED]"

    out2 = sanitize_text("2026_假期/照片.heic")
    assert "2026_假期" not in out2 and "照片.heic" not in out2
    assert out2 == "[PATH_REDACTED]"

    # 2. CJK-adjacent filenames without whitespace boundary
    out3 = sanitize_text("正在处理照片.heic完成")
    assert "照片.heic" not in out3
    assert out3 == "[FILE_REDACTED]完成"

    out4 = sanitize_text("正在处理 2026_假期/照片.heic完成")
    assert "2026_假期" not in out4 and "照片.heic" not in out4
    assert out4 == "正在处理 [PATH_REDACTED]完成"

    # 3. .localalbum/library.json and sibling subpaths
    for rel in (
        ".localalbum/library.json",
        ".localalbum/snapshots/manifest.current.json",
        ".localalbum/patches/dev1_p1.zip",
        ".localalbum/thumbs/grid/aa/bb/aabb.webp",
        ".localalbum/locks/scan.lease.json",
        ".localalbum/.staging/part0",
    ):
        redacted = sanitize_text(f"loading {rel} failed")
        assert rel not in redacted
        assert redacted == "loading [PATH_REDACTED] failed"

    # 4. 5+ level nested JSON and KV payload containers
    deep_json = '{"stage":"sync","payload":{"a":{"b":{"c":{"d":{"e":"TOP_SECRET"}}}}}}'
    redacted_json = sanitize_text(deep_json)
    assert "TOP_SECRET" not in redacted_json
    assert '"stage":"sync"' in redacted_json

    deep_kv = 'stage=sync payload={"a":{"b":{"c":{"d":{"e":"TOP_SECRET"}}}}} count=5'
    redacted_kv = sanitize_text(deep_kv)
    assert "TOP_SECRET" not in redacted_kv
    assert "stage=sync" in redacted_kv and "count=5" in redacted_kv

    brace_in_str = '{"payload":{"a":{"b":"} SECRET {"}}}'
    assert "SECRET" not in sanitize_text(brace_in_str)

    # 5. Unquoted POSIX paths with spaces before media extension without over-redacting logs
    spaced = sanitize_text("reading /mnt/t7/My Family Photos/IMG 0001.jpg failed")
    assert spaced == "reading [PATH_REDACTED] failed"

    spaced_with_api = sanitize_text(
        "GET /api/lan/v1/status ok, reading /mnt/t7/My Family Photos/IMG 0001.jpg failed"
    )
    assert spaced_with_api == "GET /api/lan/v1/status ok, reading [PATH_REDACTED] failed"

    normal_sentence = sanitize_text("mounted /mnt/t7 ok, stage=scan batch=32, processed IMG_0001.jpg")
    assert "ok, stage=scan batch=32, processed" in normal_sentence
    assert "/mnt/t7" not in normal_sentence and "IMG_0001.jpg" not in normal_sentence
