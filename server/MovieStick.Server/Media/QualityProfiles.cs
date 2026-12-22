namespace MovieStick.Server.Media;

/// <summary>A quality level the app offers (spec 4.2). Resolution is always the source's, at most 1080p; the levels
/// differ in the encoder's quality target only.</summary>
public sealed record QualityProfile(
    string Key,
    string Name,
    int GlobalQuality,
    int ExpectedVideoKbps,
    int CapVideoKbps,
    int AudioKbps);

public static class QualityProfiles
{
    /// <summary>Raised whenever a level changes, so new files are made with the new settings; files made earlier
    /// stay valid.</summary>
    public const int Version = 1;

    public static readonly QualityProfile Small = new("small", "Klein", 32, 700, 1200, 96);
    public static readonly QualityProfile Medium = new("medium", "Mittel", 29, 1000, 2000, 128);
    public static readonly QualityProfile Large = new("large", "Hoch", 26, 1400, 3000, 160);

    public static readonly IReadOnlyList<QualityProfile> All = [Small, Medium, Large];

    public static QualityProfile? Find(string? key) => All.FirstOrDefault(p => p.Key == key);

    /// <summary>Expected size of a file: video at the level's expected rate, plus each audio track.</summary>
    public static long EstimateBytes(QualityProfile profile, double seconds, int audioTracks) =>
        (long)(seconds * (profile.ExpectedVideoKbps + profile.AudioKbps * Math.Max(audioTracks, 1)) * 1000 / 8);
}
