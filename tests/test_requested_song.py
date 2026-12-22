"""Downloads must be the song that was asked for: the artist and album-name gates on
search results, and the check of a finished file's tags. The cases are real ones."""
from pathlib import Path

import pytest

from backend.services.soulseek import artist_named_in, is_requested_song, path_names_artist, title_only_in_album
from backend.soulseek.search import pick_best_results_native
from backend.soulseek.protocol.types import FileInfo, SearchResult

MB = 1024 * 1024


@pytest.mark.parametrize("artist,path", [
    ("Beck", r"media\Beck\Sea Change\05 - Lost Cause.flac"),
    ("The xx", r"Music\xx, The\2012 - Coexist\02 - Chained.flac"),
    ("bbno$", r"music\bbno_\recess\doubles.flac"),
    ("Ke$ha", r"music\Kesha\Animal\TiK ToK.flac"),
    ("Daft Punk", r"music\DaftPunk\Discovery\01.flac"),
    ("KIDZ BOP Kids", r"x\Kidz Bop - KIDZ BOP 54 - 18 - Summer Starts Now.flac"),
    ("20:02", "Z:\\#\\20\uff1a02\\faded flowers.flac"),
    ("Ice-T", "Ice\u2010T - O.G. Original Gangster - 05 - Mind Over Matter.flac"),
    ("Disclosure & Sam Smith", r"Sam Smith\Latch.flac"),
    ("Nick Cave & The Bad Seeds", r"Nick Cave\Let Love In\05.flac"),
    ("仲野順也", "ost\\仲野順也作品集\\53.flac"),
])
def test_artist_is_found_in_a_path(artist, path):
    assert artist_named_in(artist, path)


@pytest.mark.parametrize("artist,path", [
    ("Juxtaposition", r"Panic! at the Disco\Death of a Bachelor (2016)\05 - Death of a Bachelor.flac"),
    ("Mayday Parade", r"Gotye\Making Mirrors (2011)\Gotye - 03 - Somebody That I Used to Know.flac"),
    ("Hui", r"music\Shui\Winter.flac"),
    ("The Score", r"The Killers\Hot Fuss\01.flac"),
])
def test_another_artist_is_not_enough(artist, path):
    assert not artist_named_in(artist, path)


@pytest.mark.parametrize("artist,title,path,expected", [
    # the artist's name is only a word of another song's title
    ("Marino", "Thief (feat. Lil Story)", r"Rockman X\Disc 10\10-05 - The Cheerful Thief Marino.flac", False),
    ("Marino", "Thief", r"Mega Man X\1-05 Marino, The Mysterious Thief.flac", False),
    ("Dark Moor", "The Dark Moor", r"Worm\Foreverglade\Murk Above the Dark Moor.flac", False),
    ("SENSE", "Talk The Talk", r"Bobby Bare\The Singles\20 Talk Me Some Sense.mp3", False),
    # half the name from a folder, half from the file
    ("Will Dempsey", "Addicted", r"They Will Have Their Way\06 - Paul Dempsey - Addicted.flac", False),
    # a real credit
    ("Marino", "Thief (feat. Lil Story)", r"music\Marino\Thief\Thief [0SBkeg0V].mp3", True),
    ("Marino", "Thief", r"mix\03 Marino Thief.mp3", True),
    ("Marino", "Thief", r"mix\Someone - Thief (Marino Remix).mp3", True),
    ("Marino", "Thief", r"mix\Someone - Thief feat. Marino.mp3", True),
    ("David Foster", "Carol of the Bells", r"VA-Gift\09-david_foster-carol_of_the_bells_(instrumental).flac", True),
    ("B-Front", "The Unknown Galaxy", r"VA\12-b-front_-_the_unknown_galaxy.mp3", True),
    ("Wallace Collection", "Daydream", r"x\Wallace Collection_Laughing Cavalier_14_Daydream.flac", True),
    ("MAGIC!", "Rude", r"x\now 60 [2016].  33.  magic!.  rude.flac", True),
    ("Prodigy", "ONE MAN ARMY", r"OST-Spawn\09-Prodigy, Tom Morello-One Man Army.flac", True),
    ("Troels Hammer", "Conversa da Lua", r"VA\18 Conversa da Lua Troels Hammer, Clara Valente.flac", True),
])
def test_artist_name_must_be_a_credit(artist, title, path, expected):
    assert path_names_artist(artist, title, path) is expected


@pytest.mark.parametrize("title,name,expected", [
    ("Death of a Bachelor", "Panic! at the Disco - Death of a Bachelor - 01 - Victorious.flac", True),
    ("Closer to the Sun", "slightly stoopid - closer to the sun - 01-02 - babylon is falling.flac", True),
    ("Resistance", "Muse - The Resistance - 01 - Uprising.flac", True),
    ("Death of a Bachelor", "Panic! at the Disco - Death of a Bachelor - 05 - Death of a Bachelor.flac", False),
    ("Outrun", "The SteelDrivers - Outrun - 01x01 - Outrun (FLAC 24bit - 48kHz - 1611 kbps).flac", False),
    ("Holy Ghost", "01 - Holy Ghost [FLAC 16bit - 922 kbps - 44.1kHz].flac", False),
    ("This Is a Low (2012 Remaster)", "15 - This Is a Low - 2012 Remaster.flac", False),
    ("Jumper (1998 Edit)", "Third Eye Blind - Third Eye Blind - 04 - Jumper - 1998 Edit.flac", False),
    ("Lost Cause", "Beck - Lost Cause.flac", False),
])
def test_title_that_is_only_the_album_name(title, name, expected):
    assert title_only_in_album(title, "music\\folder\\" + name) is expected


@pytest.mark.parametrize("want,tags,path,expected", [
    (("Zara Larsson", "Venus"), ("Zara Larsson", "End of Time"), r"Zara Larsson\VENUS\x.flac", False),
    (("Sandaru Sathsara", "Dance Monkey"), ("Tones And I", "Dance Monkey"), r"Tones and I\x.flac", False),
    (("Marino", "Thief"), ("Shinya Okada", "The Cheerful Thief Marino"), r"ost\The Cheerful Thief Marino.flac", False),
    # another credit, spelling or tag layout for the same song
    (("Bruno Mars", "Uptown Funk"), ("Mark Ronson", "Uptown Funk (feat. Bruno Mars)"), r"Mark Ronson\x.flac", True),
    (("Baby Queen", "Colours Of You"), ("Baby Queen", "Colors of You"), r"Baby Queen\x.flac", True),
    (("The Ronettes", "Sleigh Ride"), ("Sleigh Ride", "The Ronettes"), r"dl\Sleigh Ride - The Ronettes.wav", True),
    (("Beck", "Lost Cause"), (None, None), r"Beck\Lost Cause.flac", True),
    (("Various Artists", "Lost Cause"), ("Beck", "Lost Cause"), r"mix\Lost Cause.flac", True),
])
def test_finished_file_is_checked_by_its_tags(want, tags, path, expected):
    assert is_requested_song(*want, *tags, path) is expected


@pytest.mark.asyncio
async def test_multi_word_title_of_another_artist_is_not_picked():
    def peer(name, filename):
        return SearchResult(username=name, token=1, slots_free=True, avg_speed=5_000_000, queue_length=0,
                            files=[FileInfo(filename=filename, size=40 * MB)])
    stats = {}
    picked = await pick_best_results_native(
        [peer("a", r"Panic! at the Disco\Death of a Bachelor\05 - Death of a Bachelor.flac"),
         peer("b", r"Juxtaposition\Juxtaposition - Death of a Bachelor - 01 - Victorious.flac"),
         peer("c", r"Juxtaposition\Covers\Death of a Bachelor.mp3")],
        "Juxtaposition", "Death of a Bachelor", stats=stats)
    assert [p["username"] for p in picked] == ["c"]
    assert stats["rejected"]["artist_path"] == 1 and stats["rejected"]["title"] == 1


@pytest.mark.asyncio
async def test_import_refuses_another_song_before_the_library_is_touched(tmp_path, monkeypatch):
    from backend.services import scanner
    src = tmp_path / "x.flac"
    src.write_bytes(b"audio")
    monkeypatch.setattr(scanner, "parse_audio_file", lambda *_: {
        "title": "Victorious", "artist_name": "Panic! at the Disco", "format": "flac", "file_size": 5})
    reasons: list[str] = []
    out = await scanner.import_downloaded_file(
        None, str(src), artist_hint="Juxtaposition", reasons=reasons,
        wanted=("Juxtaposition", "Death of a Bachelor", r"Panic! at the Disco\x.flac"))
    assert out is None and not Path(src).exists()
    assert reasons == ["got 'Victorious' by Panic! at the Disco, not the song asked for"]
