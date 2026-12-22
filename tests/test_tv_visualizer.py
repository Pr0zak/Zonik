"""The TV visualizer's shared settings: the new look options, moods and votes."""
import json
from pathlib import Path

from backend.api import tv_visualizer as tv

FRONTEND = Path(__file__).parent.parent / "frontend"


def test_moods_only_hold_values_the_server_accepts():
    for mood in tv.MOODS:
        assert tv._clean(mood["config"]) == mood["config"], mood["name"]


def test_moods_differ_from_each_other_and_the_defaults():
    configs = [m["config"] for m in tv.MOODS]
    assert len({tuple(sorted(c.items())) for c in configs}) == len(configs)
    assert all(any(tv.DEFAULTS[k] != v for k, v in c.items()) for c in configs)


def test_new_options_are_checked():
    cleaned = tv._clean({"glow": 9, "intensity": 4, "no_flash": True, "journey_portal": 2, "transition": 20,
                         "effect_votes": ["GYROID:-1", "BLACKHOLE:2", "GYROID:-1"]})
    assert cleaned == {"intensity": 4, "no_flash": True, "journey_portal": 2, "transition": 20,
                       "effect_votes": ["BLACKHOLE:2", "GYROID:-1"]}


def test_every_choice_has_its_default_among_the_options():
    for key, options in tv.OPTIONS.items():
        assert tv.DEFAULTS[key] in [o[0] for o in options], key


def test_every_effect_has_a_still_picture():
    # A missing or left-over one means: node scripts/render-tv-stills.mjs
    effects = {e["id"] for e in json.loads((FRONTEND / "static/tv-shaders.json").read_text())["effects"]}
    assert {p.stem for p in (FRONTEND / "src/lib/tv-stills").glob("*.webp")} == effects
