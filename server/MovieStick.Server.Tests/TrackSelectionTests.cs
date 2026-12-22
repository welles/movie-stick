using MovieStick.Server.Media;

namespace MovieStick.Server.Tests;

/// <summary>Track layouts as found in the library (spec 4.2, sample of 2026-12-21).</summary>
public class TrackSelectionTests
{
    private static MediaStream Video(int index = 0) => new(index, "video", "h264", null, null, true, false, false, false, 1920, 1080, "yuv420p", "bt709");
    private static MediaStream Cover(int index) => new(index, "video", "png", null, null, false, false, false, true);
    private static MediaStream Audio(int index, string? language, string? title = null, bool isDefault = false) =>
        new(index, "audio", "eac3", language, title, isDefault, false, false, false, Channels: 6);
    private static MediaStream Sub(int index, string? language, string? title = null, string codec = "subrip", bool forced = false, long? frames = null) =>
        new(index, "subtitle", codec, language, title, false, forced, false, false, FrameCount: frames);

    private static MediaInfo Media(params MediaStream[] streams) => new(3600, 1_000_000_000, streams);

    // The Crown S03E06: German, German AD, English original, English AD (default); many subtitles.
    private static readonly MediaInfo Crown = Media(
        Video(),
        Audio(1, "deu", "German"),
        Audio(2, "deu", "German - Audio Description"),
        Audio(3, "eng", "English [Original]"),
        Audio(4, "eng", "English - Audio Description", isDefault: true),
        Sub(5, "eng", "English [CC]"),
        Sub(6, "deu", "German"),
        Sub(7, "deu", "German"),
        Sub(8, "deu", "German [CC]"),
        Sub(9, "deu", "German [ForcedNarrative]"),
        Sub(10, "eng", "English [ForcedNarrative]"),
        Cover(11));

    [Fact]
    public void GermanTakesAllGermanTracksWithTheMainOneFirst()
    {
        var selection = TrackSelection.Select(Crown, LanguageMode.GermanElseOriginal, "en");

        Assert.Equal(0, selection.Video.Index);
        Assert.Equal([1, 2], selection.Audio.Select(a => a.SourceIndex));
        Assert.Equal(["Deutsch", "Deutsch – Audiodeskription"], selection.Audio.Select(a => a.Title));
        Assert.Equal([true, false], selection.Audio.Select(a => a.Default));

        Assert.Equal([6, 7, 9, 8], selection.Subtitles.Select(s => s.SourceIndex));
        Assert.Equal(["Deutsch", "Deutsch 2", "Deutsch (nur Fremdsprachiges)", "Deutsch (für Hörgeschädigte)"], selection.Subtitles.Select(s => s.Title));
        Assert.Equal([false, false, true, false], selection.Subtitles.Select(s => s.Forced));
    }

    [Fact]
    public void AudioDescriptionIsNeverTheMainTrackEvenIfDefault()
    {
        var selection = TrackSelection.Select(Crown, LanguageMode.Original, "en");

        Assert.Equal([3, 4], selection.Audio.Select(a => a.SourceIndex));
        Assert.Equal(["Englisch", "Englisch – Audiodeskription"], selection.Audio.Select(a => a.Title));
        Assert.True(selection.Audio[0].Default);
        Assert.False(selection.Audio[1].Default);
        // Subtitles: German and the original language.
        Assert.Contains(selection.Subtitles, s => s.SourceIndex == 6);
        Assert.Contains(selection.Subtitles, s => s.SourceIndex == 10 && s.Forced);
    }

    [Fact]
    public void GermanAndOriginalPutsGermanFirst()
    {
        var selection = TrackSelection.Select(Crown, LanguageMode.GermanAndOriginal, "en");
        Assert.Equal([1, 2, 3, 4], selection.Audio.Select(a => a.SourceIndex));
        Assert.Equal([true, false, false, false], selection.Audio.Select(a => a.Default));
    }

    [Fact]
    public void BracketedAudioDescriptionAndSeveralGermanTracks()
    {
        // Weapons: "Deutsch [Audio Description]" comes before "Deutsch".
        var weapons = Media(Video(), Audio(1, "deu", "Deutsch [Audio Description]"), Audio(2, "deu", "Deutsch"),
            Audio(3, "eng", "English [Audio Description]"), Audio(4, "eng", "English", isDefault: true), Cover(5));
        var selection = TrackSelection.Select(weapons, LanguageMode.GermanElseOriginal, "en");
        Assert.Equal([2, 1], selection.Audio.Select(a => a.SourceIndex));
        Assert.True(selection.Audio[0].Default);
    }

    [Fact]
    public void SeveralGermanTracksWithEqualChannelsKeepTheDefaultOne()
    {
        // Like Fluch der Karibik 5: two German "Stereo" tracks; here the second carries the default flag.
        var potc = Media(Video(), Audio(1, "ger", "Stereo"), Audio(2, "ger", "Stereo", isDefault: true), Audio(3, "eng", "Stereo"));
        var selection = TrackSelection.Select(potc, LanguageMode.GermanElseOriginal, "en");
        Assert.Equal([2], selection.Audio.Select(a => a.SourceIndex));
        Assert.Equal(["Deutsch"], selection.Audio.Select(a => a.Title));
    }

    [Fact]
    public void SameVersionInTwoFormatsKeepsTheOneWithMostChannels()
    {
        // The Fall Guy: German 7.1 TrueHD and German 5.1 AC3.
        var file = Media(Video(),
            new MediaStream(1, "audio", "ac3", "deu", "Surround 5.1", true, false, false, false, Channels: 6),
            new MediaStream(2, "audio", "truehd", "deu", "Surround 7.1", false, false, false, false, Channels: 8),
            Audio(3, "deu", "Deutsch [Audio Description]"));
        var selection = TrackSelection.Select(file, LanguageMode.GermanElseOriginal, "en");
        Assert.Equal([2, 3], selection.Audio.Select(a => a.SourceIndex));
        Assert.True(selection.Audio[0].Default);
    }

    [Fact]
    public void WithoutGermanAudioTheOriginalIsTaken()
    {
        var korean = Media(Video(), Audio(1, "kor", isDefault: true), Audio(2, "eng"), Sub(3, "ger"), Sub(4, "kor"));
        var selection = TrackSelection.Select(korean, LanguageMode.GermanElseOriginal, "ko");
        Assert.Equal([1], selection.Audio.Select(a => a.SourceIndex));
        Assert.Equal("Koreanisch", selection.Audio[0].Title);
        Assert.Equal([3], selection.Subtitles.Select(s => s.SourceIndex));
    }

    [Fact]
    public void OriginalLanguageFallsBackToTheFirstNonGermanTrack()
    {
        // Jellyfin says French, but the file has no French audio.
        var file = Media(Video(), Audio(1, "ger"), Audio(2, "eng"));
        Assert.Equal("eng", TrackSelection.Select(file, LanguageMode.Original, "fr").OriginalLanguage);
        Assert.Equal("eng", TrackSelection.Select(file, LanguageMode.Original, null).OriginalLanguage);
        // A German film: the original is German.
        var german = Media(Video(), Audio(1, "ger"));
        var selection = TrackSelection.Select(german, LanguageMode.GermanAndOriginal, "de");
        Assert.Equal([1], selection.Audio.Select(a => a.SourceIndex));
    }

    [Fact]
    public void UntaggedAudioCountsAsOriginal()
    {
        var file = Media(Video(), Audio(1, null), Audio(2, "und"));
        var selection = TrackSelection.Select(file, LanguageMode.GermanElseOriginal, null);
        // Untagged tracks may be different languages: all stay.
        Assert.Equal([1, 2], selection.Audio.Select(a => a.SourceIndex));
        Assert.Equal(["Original", "Original 2"], selection.Audio.Select(a => a.Title));
    }

    [Fact]
    public void UnmarkedForcedPgsIsFoundByItsFewEvents()
    {
        // Two German PGS tracks without titles: 1500 events (full) and 40 (forced).
        var file = Media(Video(), Audio(1, "ger"),
            Sub(2, "ger", codec: "hdmv_pgs_subtitle", frames: 1500), Sub(3, "ger", codec: "hdmv_pgs_subtitle", frames: 40),
            Sub(4, "eng", codec: "hdmv_pgs_subtitle", frames: 1400));
        var selection = TrackSelection.Select(file, LanguageMode.GermanElseOriginal, "en");
        Assert.Equal([2, 3], selection.Subtitles.Select(s => s.SourceIndex));
        Assert.False(selection.Subtitles[0].Forced);
        Assert.True(selection.Subtitles[1].Forced);
    }

    [Fact]
    public void TextAndPictureSubtitlesAreNotComparedForForced()
    {
        // A full SRT (1000 cues) next to a full PGS (4500 packets, about two per caption): both are full.
        var file = Media(Video(), Audio(1, "ger"), Sub(2, "ger", frames: 1000), Sub(3, "ger", codec: "hdmv_pgs_subtitle", frames: 4500));
        var selection = TrackSelection.Select(file, LanguageMode.GermanElseOriginal, null);
        Assert.All(selection.Subtitles, s => Assert.False(s.Forced));
    }

    [Fact]
    public void OnlyAudioDescriptionStillGetsADefault()
    {
        var file = Media(Video(), Audio(1, "ger", "Deutsch (Hörfilm)"), Audio(2, "eng", "English"));
        var german = TrackSelection.Select(file, LanguageMode.GermanElseOriginal, "en");
        Assert.True(german.Audio.Single().Default);
        var both = TrackSelection.Select(file, LanguageMode.GermanAndOriginal, "en");
        Assert.Equal([false, true], both.Audio.Select(a => a.Default));
    }

    [Fact]
    public void ForcedInTheTitleCounts()
    {
        // TinkerBell: "de--forced--".
        var file = Media(Video(), Audio(1, "deu", "Deutsch"), Sub(2, "deu", "Deutsch"), Sub(3, "deu", "de--forced--"));
        var selection = TrackSelection.Select(file, LanguageMode.GermanElseOriginal, "en");
        Assert.Equal([false, true], selection.Subtitles.Select(s => s.Forced));
    }

    [Fact]
    public void UnsupportedSubtitleCodecsAreSkipped()
    {
        var file = Media(Video(), Audio(1, "ger"), Sub(2, "ger", codec: "eia_608"), Sub(3, "ger", codec: "dvd_subtitle"));
        Assert.Equal([3], TrackSelection.Select(file, LanguageMode.GermanElseOriginal, null).Subtitles.Select(s => s.SourceIndex));
    }

    [Fact]
    public void CoverIsNotTheVideo()
    {
        var file = Media(Cover(0), Video(1), Audio(2, "ger"));
        Assert.Equal(1, TrackSelection.Select(file, LanguageMode.GermanElseOriginal, null).Video.Index);
    }

    [Theory]
    [InlineData("deu", "ger")]
    [InlineData("de", "ger")]
    [InlineData("GER", "ger")]
    [InlineData("en", "eng")]
    [InlineData("pt-BR", "por")]
    [InlineData("und", null)]
    [InlineData("", null)]
    [InlineData("xyz", "xyz")]
    public void LanguagesAreNormalized(string tag, string? expected) => Assert.Equal(expected, Languages.Normalize(tag));
}
