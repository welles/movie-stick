using System.Net;
using MovieStick.Server.Media;

namespace MovieStick.Server.App;

/// <summary>What the app needs before and without a login (spec 3.1, 3.6, 4.4): the install page, the server's
/// settings and the update channel.</summary>
internal static class AppEndpoints
{
    public sealed record QualityInfo(string Key, string Name, int ExpectedVideoKbps, int CapVideoKbps, int AudioKbps, bool Default);
    public sealed record LanguageInfo(string Key, string Name, bool Default);
    public sealed record Meta(
        string ServerVersion,
        int ApiVersion,
        int MinAppVersionCode,
        int ProfileVersion,
        List<QualityInfo> Qualities,
        List<LanguageInfo> Languages,
        AndroidAppInfo? App);

    /// <summary>Raised on incompatible changes of the API; the app checks it.</summary>
    public const int ApiVersion = 1;

    private static readonly List<LanguageInfo> LanguageSettings =
    [
        new(LanguageMode.GermanElseOriginal.Key(), "Deutsch, sonst Original", true),
        new(LanguageMode.GermanAndOriginal.Key(), "Deutsch + Original", false),
        new(LanguageMode.Original.Key(), "Original", false),
    ];

    public static void MapAppEndpoints(this IEndpointRouteBuilder app)
    {
        app.MapGet("/api/meta", (AndroidApp android, Microsoft.Extensions.Options.IOptions<MovieStickOptions> options) =>
            Results.Ok(new Meta(
                BuildInfo.Commit,
                ApiVersion,
                options.Value.MinAppVersionCode,
                QualityProfiles.Version,
                QualityProfiles.All.Select(p => new QualityInfo(p.Key, p.Name, p.ExpectedVideoKbps, p.CapVideoKbps, p.AudioKbps, p == QualityProfiles.Medium)).ToList(),
                LanguageSettings,
                android.Get())));

        // Never cached on the way: a stale APK under a fresh version would fail the app's size and checksum check.
        app.MapGet("/api/app", (AndroidApp android, HttpContext http) =>
        {
            http.Response.Headers.CacheControl = "no-store";
            return android.Get() is { } info ? Results.Ok(info) : Results.NotFound();
        });

        app.MapGet($"/api/app/{AndroidApp.ApkName}", (AndroidApp android, HttpContext http) =>
        {
            http.Response.Headers.CacheControl = "no-store";
            return android.Get() is null
                ? Results.NotFound()
                : Results.File(android.ApkPath, "application/vnd.android.package-archive", AndroidApp.ApkName, enableRangeProcessing: true);
        });

        app.MapGet("/", (AndroidApp android) => Results.Content(InstallPage(android.Get()), "text/html; charset=utf-8"));
    }

    /// <summary>One page for the first install on a tablet or phone in the home network (spec 3.1).</summary>
    internal static string InstallPage(AndroidAppInfo? app)
    {
        var action = app is null
            ? "<p class=\"none\">Noch keine App verfügbar.</p>"
            : $"<a class=\"button\" href=\"/api/app/{AndroidApp.ApkName}\">App installieren</a>" +
              $"<p class=\"version\">Version {WebUtility.HtmlEncode(app.VersionName)} · {app.Size / 1_000_000.0:0.0} MB</p>";
        return $$"""
            <!DOCTYPE html>
            <html lang="de">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>Movie Stick</title>
              <style>
                body { margin: 0; min-height: 100vh; display: flex; align-items: center; justify-content: center;
                       font-family: system-ui, sans-serif; background: #1e2a4a; color: #fff; text-align: center; }
                h1 { font-size: 2.2rem; font-weight: 600; margin: 0 0 2rem; }
                .button { display: inline-block; padding: 1.1rem 2.4rem; border-radius: 999px; background: #fff;
                          color: #1e2a4a; font-size: 1.4rem; font-weight: 600; text-decoration: none; }
                .version, .none { margin-top: 1.2rem; opacity: .7; }
              </style>
            </head>
            <body>
              <main>
                <h1>Movie Stick</h1>
                {{action}}
              </main>
            </body>
            </html>
            """;
    }
}
