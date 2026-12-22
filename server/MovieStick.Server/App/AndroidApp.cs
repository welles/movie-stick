using System.Security.Cryptography;
using System.Text.Json;
using Microsoft.Extensions.Options;

namespace MovieStick.Server.App;

/// <summary>Version of the Android app the server brings along (spec 3.6).</summary>
/// <param name="VersionCode">Rises with every commit that changed android/; the app updates to a higher one.</param>
/// <param name="VersionName">Short commit hash of the build.</param>
/// <param name="Size">Size of the APK in bytes.</param>
/// <param name="Sha256">SHA-256 of the APK (lower-case hex), checked by the app before installing.</param>
public sealed record AndroidAppInfo(int VersionCode, string VersionName, long Size, string Sha256);

/// <summary>The APK of the image's commit: <c>movie-stick.apk</c> and <c>version.json</c>
/// (<c>{"versionCode": 12, "versionName": "a1b2c3d"}</c>) in the app folder, put there by CI. Absent in local builds:
/// then there is no app to offer.</summary>
public sealed class AndroidApp(IOptions<MovieStickOptions> options, IWebHostEnvironment environment)
{
    public const string ApkName = "movie-stick.apk";

    private readonly Lock gate = new();
    private (DateTime Written, long Length, DateTime VersionWritten, AndroidAppInfo Info)? cached;

    // Absolute: files are served by absolute path (a relative one would be looked up in the web root).
    private string Folder => Path.GetFullPath(options.Value.AndroidAppPath is { Length: > 0 } path ? path : Path.Combine(environment.ContentRootPath, "android"));

    public string ApkPath => Path.Combine(Folder, ApkName);

    /// <summary>The app's version, or null when there is none (missing or unreadable files).</summary>
    public AndroidAppInfo? Get()
    {
        var apk = new FileInfo(ApkPath);
        var version = Path.Combine(Folder, "version.json");
        if (!apk.Exists || !File.Exists(version)) return null;
        var versionWritten = File.GetLastWriteTimeUtc(version);
        lock (gate)
            if (cached is { } c && c.Written == apk.LastWriteTimeUtc && c.Length == apk.Length && c.VersionWritten == versionWritten)
                return c.Info;
        try
        {
            using var document = JsonDocument.Parse(File.ReadAllText(version));
            var root = document.RootElement;
            using var stream = apk.OpenRead();
            var info = new AndroidAppInfo(
                root.GetProperty("versionCode").GetInt32(),
                root.GetProperty("versionName").GetString() ?? "",
                apk.Length,
                Convert.ToHexStringLower(SHA256.HashData(stream)));
            lock (gate) cached = (apk.LastWriteTimeUtc, apk.Length, versionWritten, info);
            return info;
        }
        catch (Exception e) when (e is JsonException or KeyNotFoundException or InvalidOperationException or FormatException
                                      or IOException or UnauthorizedAccessException)
        {
            return null;
        }
    }
}
