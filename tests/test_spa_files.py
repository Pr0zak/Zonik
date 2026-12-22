"""The page route must never serve a file from outside the frontend build folder."""
import pytest
from fastapi import FastAPI
from fastapi.responses import FileResponse
from fastapi.testclient import TestClient

from backend.main import _spa_file


@pytest.fixture
def build(tmp_path):
    (tmp_path / "secret.txt").write_text("secret")
    (tmp_path / "build-old").mkdir()
    (tmp_path / "build-old" / "x.txt").write_text("secret")
    root = tmp_path / "build"
    root.mkdir()
    (root / "index.html").write_text("index")
    (root / "favicon.png").write_text("icon")
    return root


@pytest.fixture
def client(build):
    app = FastAPI()

    @app.get("/{path:path}")
    async def page(path: str):
        return FileResponse(_spa_file(build, path))

    return TestClient(app)


def test_serves_build_files_and_falls_back_to_index(client):
    assert client.get("/favicon.png").text == "icon"
    assert client.get("/library").text == "index"
    assert client.get("/").text == "index"


@pytest.mark.parametrize("prefix", ["//", "/%2f", "/%2F%2F"])
def test_absolute_path_is_refused(client, build, prefix):
    target = str(build.parent / "secret.txt").lstrip("/")
    r = client.get(f"http://testserver{prefix}{target}")
    assert r.text == "index"


@pytest.mark.parametrize("path", [
    "/..%2fsecret.txt", "/%2e%2e%2fsecret.txt", "/a/..%2f..%2fsecret.txt", "/..%2fbuild-old%2fx.txt",
])
def test_climbing_out_is_refused(client, path):
    assert client.get(path).text == "index"


def test_symlink_out_and_bad_names_are_refused(build):
    (build / "link").symlink_to(build.parent / "secret.txt")
    index = build / "index.html"
    assert _spa_file(build, "link") == index
    assert _spa_file(build, "a\0b") == index
    assert _spa_file(build, "a" * 5000) == index
