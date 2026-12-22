using System.Text.RegularExpressions;

namespace MovieStick.Server.Jellyfin;

public static partial class JellyfinIds
{
    /// <summary>Jellyfin's item ids and image tags: 32 lower-case hex digits. Checked before an id goes into a
    /// Jellyfin URL or a file name.</summary>
    public static bool IsValid(string? value) => value is not null && Pattern().IsMatch(value);

    [GeneratedRegex(@"\A[0-9a-f]{32}\z")]
    private static partial Regex Pattern();
}
