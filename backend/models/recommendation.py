from __future__ import annotations

from datetime import datetime

from sqlalchemy import ForeignKey, String, Float, Integer, DateTime, Text
from sqlalchemy.orm import Mapped, mapped_column

from backend.database import Base
from backend.models.mixins import CreatedAtMixin


class Recommendation(CreatedAtMixin, Base):
    __tablename__ = "recommendations"

    id: Mapped[str] = mapped_column(String, primary_key=True)
    # Whose taste produced it (per-user recommendations, multi-user P2).
    user_id: Mapped[str | None] = mapped_column(String, ForeignKey("users.id", ondelete="CASCADE"), index=True)
    artist: Mapped[str] = mapped_column(String, nullable=False)
    track: Mapped[str] = mapped_column(String, nullable=False)
    source: Mapped[str] = mapped_column(String)  # similar_track, similar_artist, tag, trending
    source_detail: Mapped[str | None] = mapped_column(Text)  # JSON context
    score: Mapped[float] = mapped_column(Float, default=0.0)
    score_breakdown: Mapped[str | None] = mapped_column(Text)  # JSON per-signal scores
    status: Mapped[str] = mapped_column(String, default="pending", index=True)  # pending, accepted, rejected, downloaded, expired
    feedback: Mapped[str | None] = mapped_column(String)  # thumbs_up, thumbs_down
    explanation: Mapped[str | None] = mapped_column(Text)
    # Historical column names (from when the data came from Last.fm); kept so no migration
    # is needed. lastfm_listeners holds the popularity number (Deezer rank or ListenBrainz
    # listener count) and lastfm_match the similarity (0..1) from ListenBrainz / Deezer.
    lastfm_listeners: Mapped[int | None] = mapped_column(Integer)
    lastfm_match: Mapped[float | None] = mapped_column(Float)
    image_url: Mapped[str | None] = mapped_column(String)
    preview_url: Mapped[str | None] = mapped_column(String)
    expires_at: Mapped[datetime | None] = mapped_column(DateTime)
