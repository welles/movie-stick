using System.Globalization;
using System.Text.Json.Serialization;

namespace MovieStick.Server.Media;

/// <summary>What ffprobe says about a file (the parts the service uses).</summary>
public sealed record MediaInfo(double DurationSeconds, long SizeBytes, IReadOnlyList<MediaStream> Streams)
{
    public MediaStream? MainVideo => Streams.FirstOrDefault(s => s.Type == "video" && !s.AttachedPicture);

    /// <summary>Length of the main video; the container's duration is the longest track, which may be one that is
    /// not taken over (e.g. an audio track that runs on).</summary>
    public double VideoDurationSeconds => MainVideo?.DurationSeconds ?? DurationSeconds;

    /// <summary>Average bit rate of the whole file in bit/s (from size and duration, not from metadata).</summary>
    public double AverageBitRate => DurationSeconds > 0 ? SizeBytes * 8 / DurationSeconds : 0;
}

public sealed record MediaStream(
    int Index,
    string Type,
    string Codec,
    string? Language,
    string? Title,
    bool Default,
    bool Forced,
    bool HearingImpaired,
    bool AttachedPicture,
    int? Width = null,
    int? Height = null,
    string? PixelFormat = null,
    string? ColorTransfer = null,
    int? Channels = null,
    // Number of frames or subtitle events from the muxer's statistics tags (mkvmerge), if present.
    long? FrameCount = null,
    double? DurationSeconds = null,
    string? FieldOrder = null)
{
    private static readonly HashSet<string> TextSubtitleCodecs = ["subrip", "srt", "ass", "ssa", "webvtt", "mov_text", "text"];
    private static readonly HashSet<string> BitmapSubtitleCodecs = ["hdmv_pgs_subtitle", "dvd_subtitle", "dvb_subtitle"];

    public bool IsTextSubtitle => Type == "subtitle" && TextSubtitleCodecs.Contains(Codec);
    public bool IsBitmapSubtitle => Type == "subtitle" && BitmapSubtitleCodecs.Contains(Codec);

    /// <summary>Interlaced video (DVD, TV recordings), deinterlaced before encoding.</summary>
    public bool IsInterlaced => FieldOrder is "tt" or "bb" or "tb" or "bt";

    /// <summary>10-bit or HDR (PQ/HLG) video, which is tone-mapped to 8-bit SDR.</summary>
    public bool IsHdrOrHighBitDepth =>
        ColorTransfer is "smpte2084" or "arib-std-b67" || (PixelFormat?.Contains("10") ?? false) || (PixelFormat?.Contains("12") ?? false);
}

/// <summary>ffprobe's JSON (<c>-print_format json -show_format -show_streams</c>).</summary>
internal sealed class FfprobeOutput
{
    [JsonPropertyName("streams")] public List<FfprobeStream> Streams { get; set; } = [];
    [JsonPropertyName("format")] public FfprobeFormat? Format { get; set; }

    public MediaInfo ToMediaInfo()
    {
        var duration = double.TryParse(Format?.Duration, NumberStyles.Float, CultureInfo.InvariantCulture, out var d) ? d : 0;
        var size = long.TryParse(Format?.Size, CultureInfo.InvariantCulture, out var s) ? s : 0;
        return new MediaInfo(duration, size, Streams.Select(stream => stream.ToMediaStream()).ToList());
    }
}

internal sealed class FfprobeFormat
{
    [JsonPropertyName("duration")] public string? Duration { get; set; }
    [JsonPropertyName("size")] public string? Size { get; set; }
}

internal sealed class FfprobeStream
{
    [JsonPropertyName("index")] public int Index { get; set; }
    [JsonPropertyName("codec_type")] public string? CodecType { get; set; }
    [JsonPropertyName("codec_name")] public string? CodecName { get; set; }
    [JsonPropertyName("width")] public int? Width { get; set; }
    [JsonPropertyName("height")] public int? Height { get; set; }
    [JsonPropertyName("pix_fmt")] public string? PixelFormat { get; set; }
    [JsonPropertyName("color_transfer")] public string? ColorTransfer { get; set; }
    [JsonPropertyName("channels")] public int? Channels { get; set; }
    [JsonPropertyName("duration")] public string? Duration { get; set; }
    [JsonPropertyName("field_order")] public string? FieldOrder { get; set; }
    [JsonPropertyName("disposition")] public Dictionary<string, int>? Disposition { get; set; }
    [JsonPropertyName("tags")] public Dictionary<string, string>? Tags { get; set; }

    public MediaStream ToMediaStream()
    {
        string? Tag(string name) => Tags?.FirstOrDefault(t => t.Key.Equals(name, StringComparison.OrdinalIgnoreCase)).Value;
        bool Flag(string name) => Disposition?.GetValueOrDefault(name) == 1;
        // mkvmerge writes statistics tags with a language suffix, e.g. NUMBER_OF_FRAMES-eng.
        var frames = Tags?.FirstOrDefault(t => t.Key.StartsWith("NUMBER_OF_FRAMES", StringComparison.OrdinalIgnoreCase)).Value;
        return new MediaStream(
            Index,
            CodecType ?? "",
            CodecName ?? "",
            Tag("language"),
            Tag("title"),
            Flag("default"),
            Flag("forced"),
            Flag("hearing_impaired"),
            Flag("attached_pic"),
            Width,
            Height,
            PixelFormat,
            ColorTransfer,
            Channels,
            long.TryParse(frames, CultureInfo.InvariantCulture, out var count) ? count : null,
            // mkvmerge may write it with a language suffix too (DURATION-eng).
            ParseDuration(Duration, Tags?.FirstOrDefault(t => t.Key.StartsWith("DURATION", StringComparison.OrdinalIgnoreCase)).Value),
            FieldOrder);
    }

    /// <summary>The stream's duration in seconds (MP4 and others), or Matroska's DURATION tag ("01:55:12.345000000").</summary>
    private static double? ParseDuration(string? seconds, string? tag)
    {
        if (double.TryParse(seconds, NumberStyles.Float, CultureInfo.InvariantCulture, out var value) && value > 0) return value;
        if (tag is null) return null;
        var parts = tag.Split(':');
        if (parts.Length != 3) return null;
        return int.TryParse(parts[0], CultureInfo.InvariantCulture, out var h) && int.TryParse(parts[1], CultureInfo.InvariantCulture, out var m)
            && double.TryParse(parts[2], NumberStyles.Float, CultureInfo.InvariantCulture, out var s)
            ? h * 3600 + m * 60 + s
            : null;
    }
}
