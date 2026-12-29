from __future__ import annotations

from datetime import datetime

from sqlalchemy import Boolean, DateTime, ForeignKey, String
from sqlalchemy.orm import Mapped, mapped_column

from backend.database import Base


class TrackEnrichment(Base):
    """When a track's missing genre and cover were last looked for (backend/services/enrichment.py).

    `answered` is False when a source did not answer (busy, timed out): the track is then
    tried again the next night. A track the sources answered for, but without a match, waits
    for weeks.
    """
    __tablename__ = "track_enrichment"

    track_id: Mapped[str] = mapped_column(String, ForeignKey("tracks.id", ondelete="CASCADE"), primary_key=True)
    tried_at: Mapped[datetime] = mapped_column(DateTime, nullable=False, default=datetime.utcnow)
    answered: Mapped[bool] = mapped_column(Boolean, nullable=False, default=True)
