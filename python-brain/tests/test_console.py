"""Synthetic frames only. No network, Android device, or production database required."""

import json
from pathlib import Path

import cv2
import numpy as np
import pytest
from fastapi.testclient import TestClient

from app.config import Settings
from app.main import create_app
from app.storage.state_store import StateStore
from app.vision.template_matcher import TemplateMatcher
from tests.test_tick_endpoint import _meta_json, _synthetic_popup_frame_and_template

HEADERS = {"Authorization": "Bearer console-test-only"}
API = "/v1/admin"
CROP = {"name": "close_x", "x": 192, "y": 12, "width": 24, "height": 24}


@pytest.fixture()
def fixture(tmp_path):
    directory = tmp_path / "samples"
    directory.mkdir()
    webp, _ = _synthetic_popup_frame_and_template()
    (directory / "sample.webp").write_bytes(webp)
    templates = tmp_path / "templates"
    templates.mkdir()
    (templates / "templates.json").write_text(
        json.dumps(
            {
                "templates": [
                    {
                        "name": "close_x",
                        "file": "close_x.png",
                        "threshold": 0.79,
                        "roi": [0.7, 0, 1, 0.4],
                    }
                ]
            }
        )
    )
    cfg = Settings(
        api_token="console-test-only",
        db_path=":memory:",
        templates_dir=str(templates),
        debug_save_frames_dir=str(directory),
        debug_save_frames_max=2,
    )
    db = StateStore()
    with TestClient(create_app(cfg, state_store=db), headers=HEADERS) as client:
        yield client, directory, templates, db
    db.close()


def _index(client):
    response = client.get(API + "/frames")
    assert response.status_code == 200, response.text
    return response.json()


def _first(client):
    return API + "/frames/" + _index(client)["frames"][0]["id"]


@pytest.mark.parametrize(
    ("method", "url"),
    [
        ("GET", "/frames"),
        ("GET", "/frames/foo"),
        ("DELETE", "/frames/foo"),
        ("PUT", "/capture"),
        ("POST", "/frames/foo/templates"),
        ("POST", "/frames/foo/replay"),
    ],
)
def test_auth_precedes_every_admin_operation(method, url):
    client = TestClient(create_app(Settings(api_token="test")))
    assert client.request(method, API + url).status_code == 401
    assert client.request(method, API + url, headers=HEADERS).status_code == 403
    assert client.request(method, API + url + "?token=test").status_code == 401


def test_static_shell_is_public_and_contains_no_credentials():
    client = TestClient(create_app(Settings(api_token="never-include-me")))
    for path in ("/console", "/console/", "/console/app.js", "/console/app.css"):
        response = client.get(path)
        assert response.status_code == 200
        assert "never-include-me" not in response.text
        assert "no-store" in response.headers["Cache-Control"]
        assert "frame-ancestors 'none'" in response.headers["Content-Security-Policy"]


def test_no_directory_cannot_be_enabled_via_console():
    client = TestClient(
        create_app(Settings(api_token="console-test-only", debug_save_frames_dir="")),
        headers=HEADERS,
    )
    assert not _index(client)["configured"]
    assert client.put(API + "/capture", json={"enabled": True}).status_code == 409
    assert client.put(API + "/capture", json={"enabled": True, "path": "/tmp"}).status_code == 422


def test_pause_resume_cap_and_originals(fixture):
    client, directory, _, _ = fixture
    path = _first(client)
    response = client.get(path)
    assert response.content == (directory / "sample.webp").read_bytes()
    assert response.headers["content-type"] == "image/webp"
    assert "no-store" in response.headers["cache-control"]
    assert str(directory) not in client.get(API + "/frames").text
    for seq, enabled in enumerate((False, True, True), 1):
        assert client.put(API + "/capture", json={"enabled": enabled}).status_code == 200
        result = client.post(
            "/v1/agent/tick",
            files={
                "meta": (None, _meta_json(seq), "application/json"),
                "frame": ("frame.webp", response.content, "image/webp"),
            },
        )
        assert result.status_code == 200
        status = client.get("/v1/status").json()
        assert status["debug_save_frames_enabled"] is enabled
        assert status["saved_frames_count"] == (2 if enabled else 0)
        assert len(_index(client)["frames"]) == (2 if enabled else 1)
    assert client.delete(path).status_code == 204
    assert client.delete(path).status_code == 404
    assert len(_index(client)["frames"]) == 1


def test_stale_selections_symlinks_and_corrupt_frames(fixture):
    client, directory, _, _ = fixture
    old = _first(client)
    outside = directory.parent / "private.webp"
    outside.write_bytes(b"not a sample")
    (directory / "link.webp").symlink_to(outside)
    (directory / "other.txt").write_bytes(b"not webp")
    (directory / "sample.webp").write_bytes(b"broken")
    assert client.delete(old).status_code == 404
    assert client.get(API + "/frames/private.webp").status_code == 404
    assert len(_index(client)["frames"]) == 1
    assert _index(client)["frames"][0]["width"] == 0
    broken = _first(client)
    assert client.get(broken).status_code == 422
    assert client.post(broken + "/replay").status_code == 422
    assert client.delete(broken).status_code == 204
    assert not _index(client)["frames"]
    assert outside.read_bytes() == b"not a sample"


@pytest.mark.parametrize(
    "patch",
    [
        {"name": "../bad"},
        {"name": "x.png"},
        {"width": 1},
        {"height": -5},
        {"x": 239},
        {"x": 0},
        {"y": 0.2},
        {"file": "test"},
    ],
)
def test_invalid_crop_does_not_create_files(fixture, patch):
    client, _, templates, _ = fixture
    response = client.post(_first(client) + "/templates", json=CROP | patch)
    assert response.status_code == 422
    assert not (templates / ".console").exists()


def test_solid_color(fixture):
    client, directory, _, _ = fixture
    ok, buf = cv2.imencode(".webp", np.zeros((120, 240, 3), np.uint8))
    assert ok
    (directory / "sample.webp").write_bytes(buf.tobytes())
    path = _first(client) + "/templates"
    assert client.post(path, json=CROP).status_code == 422


def test_symlinked_draft_directory(fixture):
    client, directory, templates, _ = fixture
    path = _first(client) + "/templates"
    (templates / ".console").symlink_to(directory, target_is_directory=True)
    assert client.post(path, json=CROP).status_code == 409
    assert not (directory / "templates.json").exists()


def test_save_and_replay_does_not_mutate_live_session(fixture):
    client, directory, templates, db = fixture
    live = (templates / "templates.json").read_bytes()
    path = _first(client)
    db.check_and_update_seq_id("real", 100)
    before = db.get_session("real")
    assert client.post(path + "/replay").json()["decision"]["state_label"] == "UNKNOWN"
    result = client.post(path + "/templates", json=CROP)
    assert result.status_code == 200, result.text
    assert result.json()["score"] > 0.99
    assert result.json()["threshold"] == 0.79
    assert client.post(path + "/templates", json=CROP).status_code == 409
    assert client.post(path + "/templates", json=CROP | {"replace": True}).is_success
    assert len(list((templates / ".console").glob("before-*.json"))) == 1
    assert _index(client)["drafts"] == ["close_x"]
    assert TemplateMatcher(templates / ".console").template_names == ["close_x"]
    assert client.get("/v1/status").json()["enabled_templates_count"] == 0
    result = client.post(path + "/replay").json()
    assert result["offline"] is True
    assert result["decision"]["state_label"] == "POPUP_CLEAR"
    assert result["decision"]["actions"][0]["type"] == "TAP"
    assert result["matches"][0]["bbox_norm"] == pytest.approx([0.8, 0.1, 0.9, 0.3])
    assert db.get_session("real") == before
    assert db.get_session("offline") is None
    assert (templates / "templates.json").read_bytes() == live
    assert len(list(directory.iterdir())) == 1


def test_failed_publish_keeps_previous_draft(fixture, monkeypatch):
    client, _, templates, _ = fixture
    path = _first(client) + "/templates"
    assert client.post(path, json=CROP).is_success
    manifest = templates / ".console" / "templates.json"
    previous = manifest.read_bytes()

    def denied(*args):
        raise PermissionError("private detail")

    monkeypatch.setattr(Path, "replace", denied)
    result = client.post(path, json=CROP | {"replace": True})
    assert result.status_code == 503
    assert "private detail" not in result.text
    assert previous == manifest.read_bytes()
    assert len(list(manifest.parent.glob("*.png"))) == 1


def test_replay_marks_unverified_drag_and_tracks_moved_slot(fixture):
    client, directory, _, db = fixture
    rng = np.random.default_rng(33)
    frame = rng.integers(0, 255, (120, 240, 3), dtype=np.uint8)

    def store_frame():
        ok, webp = cv2.imencode(".webp", frame, [cv2.IMWRITE_WEBP_QUALITY, 101])
        assert ok
        (directory / "sample.webp").write_bytes(webp.tobytes())

    def save(name, x, y):
        result = client.post(
            _first(client) + "/templates",
            json={
                "name": name,
                "x": x,
                "y": y,
                "width": 20,
                "height": 20,
            },
        )
        assert result.status_code == 200

    store_frame()
    save("free_slot", 50, 40)
    save("production_panel", 110, 75)
    first = client.post(_first(client) + "/replay").json()
    assert first["default_drag_origin"] is True
    save("prod_item", 30, 85)
    frame[40:60, 155:175] = frame[40:60, 50:70].copy()
    frame[40:60, 50:70] = 0
    store_frame()
    second = client.post(_first(client) + "/replay").json()
    assert not second["default_drag_origin"]
    assert len(second["matches"]) == 3
    drag = second["decision"]["actions"][0]
    assert drag["type"] == "BEZIER_DRAG"
    assert drag["start"] == pytest.approx([40 / 240, 95 / 120])
    assert drag["end"] == pytest.approx([165 / 240, 50 / 120])
    assert db.get_session("offline") is None
    assert db.get_building_timers("offline") == []


def test_broken_manifest_is_not_overwritten(fixture):
    client, _, templates, _ = fixture
    path = _first(client)
    directory = templates / ".console"
    directory.mkdir()
    manifest = directory / "templates.json"
    manifest.write_text("{")
    assert client.post(path + "/templates", json=CROP).status_code == 409
    assert manifest.read_text() == "{"
    assert client.get("/v1/status").status_code == 200
