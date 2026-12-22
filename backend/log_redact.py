"""Keep sign-in secrets out of the logs.

Clients sign in with query parameters (Subsonic's design: apiKey, or t+s, or p), and
uvicorn's access log prints the full query string. Outgoing requests can carry a
service's API key in the same way. The values are masked as each log record is made,
so every logger, handler and formatter in the process is covered.
"""
from __future__ import annotations

import logging
import re

MASK = "***"

# In a query string only (after ? or &), so ordinary "t=" text in a message is kept.
_QUERY_SECRET = re.compile(
    r"([?&](?:apiKey|api_key|key|t|s|p|token|device_token|access_token|refresh_token|"
    r"password|secret|client_secret|sk|sig|api_sig)=)[^&\s\"'<>]+",
    re.IGNORECASE,
)
_BEARER = re.compile(r"(\bBearer\s+)[A-Za-z0-9._~+/=-]{8,}", re.IGNORECASE)


def redact(text: str) -> str:
    """The text with the values of secret query parameters and bearer tokens masked."""
    if "=" in text:
        text = _QUERY_SECRET.sub(rf"\g<1>{MASK}", text)
    if "earer" in text or "EARER" in text:
        text = _BEARER.sub(rf"\g<1>{MASK}", text)
    return text


def _redact_arg(value):
    """A log argument, replaced only when its text holds a secret (a URL object or an
    exception becomes a string then; numbers and everything else pass through)."""
    if value is None or isinstance(value, (int, float)):
        return value
    try:
        text = value if isinstance(value, str) else str(value)
    except Exception:
        return value
    clean = redact(text)
    return value if clean == text else clean


def install() -> None:
    """Mask secrets in every log record this process makes from now on. Safe to call twice."""
    make = logging.getLogRecordFactory()
    if getattr(make, "_redacts", False):
        return

    def factory(*args, **kwargs):
        record = make(*args, **kwargs)
        record.msg = _redact_arg(record.msg)
        if isinstance(record.args, tuple):
            record.args = tuple(_redact_arg(a) for a in record.args)
        elif isinstance(record.args, dict):
            record.args = {k: _redact_arg(v) for k, v in record.args.items()}
        return record

    factory._redacts = True
    logging.setLogRecordFactory(factory)
    # Tracebacks are turned into text later, by the formatter.
    plain = logging.Formatter.formatException
    logging.Formatter.formatException = lambda self, ei: redact(plain(self, ei))
