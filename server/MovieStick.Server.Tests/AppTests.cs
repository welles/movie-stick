using System.Net;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json.Nodes;

namespace MovieStick.Server.Tests;

public class AppTests
{
    private static async Task<byte[]> PutApkAsync(TestApp app, int versionCode = 7)
    {
        Directory.CreateDirectory(app.AndroidAppPath);
        var apk = RandomNumberGenerator.GetBytes(4096);
        await File.WriteAllBytesAsync(Path.Combine(app.AndroidAppPath, "movie-stick.apk"), apk);
        await File.WriteAllTextAsync(Path.Combine(app.AndroidAppPath, "version.json"), $$"""{"versionCode": {{versionCode}}, "versionName": "abc1234"}""");
        return apk;
    }

    [Fact]
    public async Task MetaNeedsNoLogin()
    {
        using var app = new TestApp();
        var meta = await app.CreateClient().GetFromJsonAsync<JsonObject>("/api/meta");
        Assert.Equal(1, meta!["apiVersion"]!.GetValue<int>());
        Assert.Equal(["small", "medium", "large"], meta["qualities"]!.AsArray().Select(q => q!["key"]!.GetValue<string>()));
        Assert.Equal("medium", meta["qualities"]!.AsArray().Single(q => q!["default"]!.GetValue<bool>())!["key"]!.GetValue<string>());
        Assert.Equal(["de", "de+orig", "orig"], meta["languages"]!.AsArray().Select(l => l!["key"]!.GetValue<string>()));
        Assert.Null(meta["app"]);
    }

    [Fact]
    public async Task UpdateChannelOffersTheApkWithItsChecksum()
    {
        using var app = new TestApp();
        var client = app.CreateClient();
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync("/api/app")).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync("/api/app/movie-stick.apk")).StatusCode);

        var apk = await PutApkAsync(app);
        var response = await client.GetAsync("/api/app");
        Assert.Equal("no-store", response.Headers.CacheControl!.ToString());
        var info = await response.Content.ReadFromJsonAsync<JsonObject>();
        Assert.Equal(7, info!["versionCode"]!.GetValue<int>());
        Assert.Equal(4096, info["size"]!.GetValue<long>());
        Assert.Equal(Convert.ToHexStringLower(SHA256.HashData(apk)), info["sha256"]!.GetValue<string>());

        var download = await client.GetAsync("/api/app/movie-stick.apk");
        Assert.Equal("application/vnd.android.package-archive", download.Content.Headers.ContentType!.MediaType);
        Assert.Equal(apk, await download.Content.ReadAsByteArrayAsync());
    }

    [Fact]
    public async Task InstallPageLinksTheApk()
    {
        using var app = new TestApp();
        var client = app.CreateClient();
        Assert.Contains("Noch keine App verfügbar", await client.GetStringAsync("/"));

        await PutApkAsync(app);
        var page = await client.GetStringAsync("/");
        Assert.Contains("href=\"/api/app/movie-stick.apk\"", page);
        Assert.Contains("Version abc1234", page);
    }
}
