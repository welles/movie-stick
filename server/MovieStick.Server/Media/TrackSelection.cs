using System.Text.RegularExpressions;

namespace MovieStick.Server.Media;

/// <summary>Which languages go onto the stick (app setting, spec 4.2).</summary>
public enum LanguageMode
{
    /// <summary>German; if there is no German audio, the original language.</summary>
    GermanElseOriginal,
    GermanAndOriginal,
    Original,
}

public static class LanguageModes
{
    public static string Key(this LanguageMode mode) => mode switch
    {
        LanguageMode.GermanElseOriginal => "de",
        LanguageMode.GermanAndOriginal => "de+orig",
        LanguageMode.Original => "orig",
        _ => throw new ArgumentOutOfRangeException(nameof(mode)),
    };

    public static LanguageMode? Parse(string? key) => key switch
    {
        "de" => LanguageMode.GermanElseOriginal,
        "de+orig" => LanguageMode.GermanAndOriginal,
        "orig" => LanguageMode.Original,
        _ => null,
    };
}

/// <summary>A track that goes into the output file, in output order.</summary>
public sealed record SelectedTrack(int SourceIndex, string? Language, string Title, bool Default, bool Forced = false);

public sealed partial record TrackSelection(MediaStream Video, IReadOnlyList<SelectedTrack> Audio, IReadOnlyList<SelectedTrack> Subtitles, string? OriginalLanguage)
{
    /// <summary>Spec 4.2: per chosen language one normal audio track (most channels) plus audio description and
    /// commentary, and all subtitles; the main track of the first language
    /// first and default; audio description and commentary last, never default, clearly named.</summary>
    public static TrackSelection Select(MediaInfo media, LanguageMode mode, string? jellyfinOriginalLanguage)
    {
        var video = media.MainVideo ?? throw new InvalidOperationException("The file has no video track.");
        var audio = media.Streams.Where(s => s.Type == "audio").ToList();
        var subtitles = media.Streams.Where(s => s.IsTextSubtitle || s.IsBitmapSubtitle).ToList();

        var original = OriginalLanguageOf(audio, jellyfinOriginalLanguage);
        var hasGerman = audio.Any(s => Languages.Normalize(s.Language) == Languages.German);

        List<string?> audioLanguages = mode switch
        {
            LanguageMode.GermanElseOriginal => [hasGerman ? Languages.German : original],
            LanguageMode.GermanAndOriginal => hasGerman ? Distinct(Languages.German, original) : [original],
            LanguageMode.Original => [original],
            _ => throw new ArgumentOutOfRangeException(nameof(mode)),
        };
        List<string?> subtitleLanguages = mode == LanguageMode.GermanElseOriginal
            ? [Languages.German]
            : Distinct(Languages.German, original);

        var selectedAudio = new List<SelectedTrack>();
        foreach (var language in audioLanguages)
            selectedAudio.AddRange(AudioOf(audio.Where(s => Languages.Normalize(s.Language) == language).ToList(), language, first: selectedAudio.Count == 0));

        // The first language may have only audio description or commentary: then the first normal track of the
        // following languages, or else the first track, is the default, so players do not guess.
        if (selectedAudio.Count > 0 && !selectedAudio.Any(a => a.Default))
        {
            var fallback = selectedAudio.FindIndex(a => !a.Title.Contains(" – ", StringComparison.Ordinal));
            if (fallback < 0) fallback = 0;
            selectedAudio[fallback] = selectedAudio[fallback] with { Default = true };
        }

        var selectedSubtitles = new List<SelectedTrack>();
        foreach (var language in subtitleLanguages)
            selectedSubtitles.AddRange(SubtitlesOf(subtitles.Where(s => Languages.Normalize(s.Language) == language).ToList(), language));

        return new TrackSelection(video, selectedAudio, selectedSubtitles, original);
    }

    /// <summary>Jellyfin's original language if the file has audio in it; else the first audio track that is not
    /// German (untagged counts as not German); else German.</summary>
    internal static string? OriginalLanguageOf(IReadOnlyList<MediaStream> audio, string? jellyfinOriginalLanguage)
    {
        var fromJellyfin = Languages.Normalize(jellyfinOriginalLanguage);
        if (fromJellyfin is not null && audio.Any(s => Languages.Normalize(s.Language) == fromJellyfin)) return fromJellyfin;
        var firstOther = audio.FirstOrDefault(s => Languages.Normalize(s.Language) != Languages.German);
        return firstOther is not null ? Languages.Normalize(firstOther.Language) : Languages.German;
    }

    private static IEnumerable<SelectedTrack> AudioOf(List<MediaStream> tracks, string? language, bool first)
    {
        var name = Languages.Name(language);
        // One normal track per language: several are the same version in different formats (7.1 TrueHD and 5.1 AC3),
        // which become the same stereo track. Kept: most channels, then the default, then the first. Untagged tracks
        // may be different languages: all of them stay.
        var normal = tracks.Where(t => Kind(t.Title) == AudioKind.Normal)
            .OrderByDescending(t => t.Channels ?? 0)
            .ThenByDescending(t => t.Default)
            .ToList();
        var main = normal.FirstOrDefault();
        var ordered = new List<MediaStream>();
        if (main is not null) ordered.Add(main);
        if (language is null) ordered.AddRange(tracks.Where(t => Kind(t.Title) == AudioKind.Normal && t != main));
        ordered.AddRange(tracks.Where(t => Kind(t.Title) == AudioKind.AudioDescription));
        ordered.AddRange(tracks.Where(t => Kind(t.Title) == AudioKind.Commentary));

        var number = 0;
        foreach (var track in ordered)
        {
            var title = Kind(track.Title) switch
            {
                AudioKind.AudioDescription => $"{name} – Audiodeskription",
                AudioKind.Commentary => $"{name} – Kommentar",
                _ => ++number == 1 ? name : $"{name} {number}",
            };
            yield return new SelectedTrack(track.Index, language, title, Default: first && track == main);
        }
    }

    private static IEnumerable<SelectedTrack> SubtitlesOf(List<MediaStream> tracks, string? language)
    {
        var name = Languages.Name(language);
        // A forced track that is not marked as such has far fewer events than the full one of its language. Compared
        // within text or within picture subtitles only: mkvmerge counts about two packets per PGS caption, one per SRT cue.
        long MostEvents(bool bitmap) => tracks.Where(t => !IsMarkedForced(t) && t.IsBitmapSubtitle == bitmap)
            .Select(t => t.FrameCount ?? 0).DefaultIfEmpty(0).Max();
        bool IsForced(MediaStream t) => IsMarkedForced(t)
            || (t.FrameCount is { } frames && MostEvents(t.IsBitmapSubtitle) is var most && most > 0 && frames < most / 4.0);
        bool IsHearingImpaired(MediaStream t) => t.HearingImpaired || (t.Title is { } title && HearingImpairedPattern().IsMatch(title));

        var full = tracks.Where(t => !IsForced(t) && !IsHearingImpaired(t)).ToList();
        var forced = tracks.Where(IsForced).ToList();
        var hearingImpaired = tracks.Where(t => !IsForced(t) && IsHearingImpaired(t)).ToList();

        var number = 0;
        foreach (var track in full)
            yield return new SelectedTrack(track.Index, language, ++number == 1 ? name : $"{name} {number}", Default: false);
        foreach (var track in forced)
            yield return new SelectedTrack(track.Index, language, $"{name} (nur Fremdsprachiges)", Default: false, Forced: true);
        foreach (var track in hearingImpaired)
            yield return new SelectedTrack(track.Index, language, $"{name} (für Hörgeschädigte)", Default: false);
    }

    private static bool IsMarkedForced(MediaStream track) =>
        track.Forced || (track.Title?.Contains("forced", StringComparison.OrdinalIgnoreCase) ?? false);

    private enum AudioKind { Normal, AudioDescription, Commentary }

    private static AudioKind Kind(string? title) =>
        title is null ? AudioKind.Normal
        : AudioDescriptionPattern().IsMatch(title) ? AudioKind.AudioDescription
        : CommentaryPattern().IsMatch(title) ? AudioKind.Commentary
        : AudioKind.Normal;

    private static List<string?> Distinct(params string?[] languages)
    {
        var list = new List<string?>();
        foreach (var language in languages)
            if (!list.Contains(language)) list.Add(language);
        return list;
    }

    [GeneratedRegex(@"audio\s*-?\s*description|audiodeskription|h[öo]rfilm|sehbehindert|descriptive|\bAD\b", RegexOptions.IgnoreCase)]
    private static partial Regex AudioDescriptionPattern();

    [GeneratedRegex(@"commentary|kommentar", RegexOptions.IgnoreCase)]
    private static partial Regex CommentaryPattern();

    [GeneratedRegex(@"\[CC\]|\bSDH\b|h[öo]rgesch[äa]digt|hearing", RegexOptions.IgnoreCase)]
    private static partial Regex HearingImpairedPattern();
}
