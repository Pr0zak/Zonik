"""Finding a song's choruses from its timed lyrics (backend/services/song_sections.py)."""
from backend.services.song_sections import choruses, from_loudness, from_lyrics

BPM, BAR_MS = 120, 2000  # two seconds a bar


def _part(bar: int, words: list[str], every: int = 2) -> list[list]:
    return [[bar * BAR_MS + i * every * BAR_MS, w] for i, w in enumerate(words)]


CHORUS = ["we go up", "we come down", "turn it round", "(oh) turn it round again"]


def _song():
    return (_part(4, ["one a", "one b", "one c", "one d"]) + _part(12, CHORUS)
            + _part(24, ["two a", "two b", "two c", "two d"]) + _part(32, [w.upper() + "!" for w in CHORUS]))


def test_repeated_lines_are_the_choruses():
    assert from_lyrics(_song(), BPM, 0.0, 4, [0.8] * 48) == [[12, 20], [32, 40]]


def test_starts_where_it_gets_louder_when_the_lead_in_repeats_too():
    lead = ["hold on", "hold on tight"]
    lines = _part(8, lead) + _part(12, CHORUS) + _part(20, ["b one", "b two"]) + _part(28, lead) + _part(32, CHORUS)
    energy = [0.5] * 12 + [0.95] * 8 + [0.5] * 12 + [0.95] * 8 + [0.4] * 8
    assert from_lyrics(sorted(lines), BPM, 0.0, 4, energy) == [[12, 20], [32, 40]]


def test_a_chant_inside_one_part_is_not_a_chorus():
    lines = _part(4, ["hey"] * 8, every=1) + _part(20, ["one a", "one b", "one c", "one d"])
    assert from_lyrics(lines, BPM, 0.0, 4, [0.8] * 40) == []


def test_loud_stretches_without_lyrics():
    energy = [0.3] * 16 + [0.9] * 16 + [0.35] * 16 + [0.95] * 16
    assert choruses(None, BPM, 0.0, 4, energy) == ([[16, 32], [48, 64]], "loudness")
    assert from_loudness([0.8, 0.85] * 40) == []
    assert choruses([], BPM, 0.0, 4, []) == ([], None)


def test_untimed_lyrics_are_ignored():
    assert from_lyrics([[-1, w] for w in CHORUS * 2], BPM, 0.0, 4, [0.8] * 48) == []
