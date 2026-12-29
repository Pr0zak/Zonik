"""track_enrichment: when each track's missing genre and cover were last looked for

Revision ID: u2v3w4x5y6z7
Revises: t1u2v3w4x5y6
Create Date: 2026-12-29 09:30:00.000000

A new table only; init_db's create_all also creates it on servers upgraded by upgrade.sh.
"""
from typing import Sequence, Union

import sqlalchemy as sa
from alembic import op


revision: str = "u2v3w4x5y6z7"
down_revision: Union[str, None] = "t1u2v3w4x5y6"
branch_labels: Union[str, Sequence[str], None] = None
depends_on: Union[str, Sequence[str], None] = None


def upgrade() -> None:
    if "track_enrichment" in sa.inspect(op.get_bind()).get_table_names():
        return
    op.create_table(
        "track_enrichment",
        sa.Column("track_id", sa.String(), sa.ForeignKey("tracks.id", ondelete="CASCADE"), primary_key=True),
        sa.Column("tried_at", sa.DateTime(), nullable=False),
        sa.Column("answered", sa.Boolean(), nullable=False),
    )


def downgrade() -> None:
    op.drop_table("track_enrichment")
