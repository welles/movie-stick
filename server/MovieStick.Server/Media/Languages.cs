namespace MovieStick.Server.Media;

/// <summary>Language tags of tracks (ISO 639-2, sometimes 639-1) and Jellyfin's original language (ISO 639-1),
/// normalised to one ISO 639-2/B code each, with German names for track titles.</summary>
public static class Languages
{
    public const string German = "ger";

    private static readonly (string Code, string Name, string[] Aliases)[] Known =
    [
        ("ger", "Deutsch", ["deu", "de"]),
        ("eng", "Englisch", ["en"]),
        ("fre", "Französisch", ["fra", "fr"]),
        ("spa", "Spanisch", ["es"]),
        ("ita", "Italienisch", ["it"]),
        ("por", "Portugiesisch", ["pt"]),
        ("dut", "Niederländisch", ["nld", "nl"]),
        ("swe", "Schwedisch", ["sv"]),
        ("dan", "Dänisch", ["da"]),
        ("nor", "Norwegisch", ["no", "nob", "nb", "nno", "nn"]),
        ("fin", "Finnisch", ["fi"]),
        ("pol", "Polnisch", ["pl"]),
        ("cze", "Tschechisch", ["ces", "cs"]),
        ("hun", "Ungarisch", ["hu"]),
        ("rus", "Russisch", ["ru"]),
        ("ukr", "Ukrainisch", ["uk"]),
        ("tur", "Türkisch", ["tr"]),
        ("gre", "Griechisch", ["ell", "el"]),
        ("jpn", "Japanisch", ["ja"]),
        ("kor", "Koreanisch", ["ko"]),
        ("chi", "Chinesisch", ["zho", "zh", "cmn", "yue"]),
        ("hin", "Hindi", ["hi"]),
        ("ara", "Arabisch", ["ar"]),
        ("heb", "Hebräisch", ["he"]),
        ("tha", "Thailändisch", ["th"]),
        ("ice", "Isländisch", ["isl", "is"]),
        ("lat", "Latein", ["la"]),
    ];

    private static readonly Dictionary<string, string> CodeByTag = Known
        .SelectMany(l => l.Aliases.Append(l.Code).Select(alias => (alias, l.Code)))
        .ToDictionary(x => x.alias, x => x.Code, StringComparer.OrdinalIgnoreCase);

    private static readonly Dictionary<string, string> NameByCode = Known.ToDictionary(l => l.Code, l => l.Name);

    /// <summary>The ISO 639-2/B code, or null for missing, "und" and other placeholders.</summary>
    public static string? Normalize(string? tag)
    {
        if (string.IsNullOrWhiteSpace(tag)) return null;
        var value = tag.Trim().Split('-', '_')[0];
        if (value.Equals("und", StringComparison.OrdinalIgnoreCase) || value.Equals("mis", StringComparison.OrdinalIgnoreCase)
            || value.Equals("zxx", StringComparison.OrdinalIgnoreCase) || value.Equals("mul", StringComparison.OrdinalIgnoreCase))
            return null;
        return CodeByTag.TryGetValue(value, out var code) ? code : value.ToLowerInvariant();
    }

    /// <summary>German name for a track title; unknown codes keep their code, no language is "Original".</summary>
    public static string Name(string? code) =>
        code is null ? "Original" : NameByCode.TryGetValue(code, out var name) ? name : code;
}
