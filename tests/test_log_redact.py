"""Sign-in secrets must not reach the logs (backend/log_redact.py)."""
import io
import logging

import httpx
import pytest
from uvicorn.logging import AccessFormatter

from backend import log_redact
from backend.log_redact import redact


@pytest.fixture
def capture():
    before, fmt = logging.getLogRecordFactory(), logging.Formatter.formatException
    log_redact.install()
    out = io.StringIO()
    logger = logging.getLogger("test.redact")
    logger.setLevel(logging.INFO)
    logger.propagate = False
    handler = logging.StreamHandler(out)
    logger.addHandler(handler)
    yield logger, handler, out
    logger.removeHandler(handler)
    logging.setLogRecordFactory(before)
    logging.Formatter.formatException = fmt


@pytest.mark.parametrize("name", ["apiKey", "apikey", "t", "s", "p", "token", "api_key", "client_secret"])
def test_secret_parameters_are_masked(name):
    assert redact(f"/rest/ping.view?u=me&{name}=abc123&v=1.16.1") == f"/rest/ping.view?u=me&{name}=***&v=1.16.1"


def test_other_text_is_kept():
    for text in ("/rest/getCoverArt.view?id=5&size=200&c=ZonikApp", "took t=5 s=3", "/api/tracks?sort=title"):
        assert redact(text) == text
    assert redact("Authorization: Bearer abcdefghijkl") == "Authorization: Bearer ***"


def test_uvicorn_access_line(capture):
    logger, handler, out = capture
    handler.setFormatter(AccessFormatter('%(client_addr)s - "%(request_line)s" %(status_code)s', use_colors=False))
    logger.info('%s - "%s %s HTTP/%s" %d', "10.0.0.8:1", "GET", "/rest/stream.view?id=7&apiKey=hunter2&c=ZonikApp", "1.1", 200)
    assert out.getvalue() == '10.0.0.8:1 - "GET /rest/stream.view?id=7&apiKey=***&c=ZonikApp HTTP/1.1" 200 OK\n'


def test_url_objects_exceptions_and_tracebacks(capture):
    logger, _, out = capture
    url = httpx.URL("https://ws.example/2.0/?method=x&api_key=hunter2")
    logger.info('HTTP Request: %s %s "%s %d"', "GET", url, "HTTP/1.1", 200)
    logger.warning(f"failed: {url}")
    try:
        raise RuntimeError(f"for url '{url}'")
    except RuntimeError as e:
        logger.exception("lookup failed: %s", e)
    text = out.getvalue()
    assert "hunter2" not in text and text.count("api_key=***") >= 4 and '"HTTP/1.1 200"' in text


def test_install_twice_is_harmless(capture):
    first = logging.getLogRecordFactory()
    log_redact.install()
    assert logging.getLogRecordFactory() is first
