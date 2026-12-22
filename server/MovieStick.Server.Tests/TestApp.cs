using System.Net.Http.Json;
using Microsoft.AspNetCore.Hosting;
using Microsoft.AspNetCore.Mvc.Testing;
using Microsoft.Extensions.DependencyInjection;
using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Tests;

/// <summary>The server with a fake Jellyfin and its own temporary data and cache directories.</summary>
public sealed class TestApp : WebApplicationFactory<Program>
{
    public string CachePath => Path.Combine(root, "cache");
    public string AndroidAppPath => Path.Combine(root, "android");

    private readonly string root = Path.Combine(Path.GetTempPath(), "movie-stick-tests", Guid.NewGuid().ToString("N"));

    public FakeJellyfin Jellyfin { get; } = new();
    public int LoginAttemptsPerMinute { get; init; } = 1000;
    public double CacheGigabytes { get; init; } = 500;
    public string FfprobePath { get; init; } = "ffprobe";

    public MovieStick.Server.Jobs.TranscodeQueue Queue => Services.GetRequiredService<MovieStick.Server.Jobs.TranscodeQueue>();

    protected override void ConfigureWebHost(IWebHostBuilder builder)
    {
        builder.UseSetting("MovieStick:DataPath", Path.Combine(root, "data"));
        builder.UseSetting("MovieStick:Cache:Path", Path.Combine(root, "cache"));
        builder.UseSetting("MovieStick:Jellyfin:Url", "http://jellyfin.test");
        builder.UseSetting("MovieStick:Auth:LoginAttemptsPerMinute", LoginAttemptsPerMinute.ToString());
        builder.UseSetting("MovieStick:Cache:MaxGigabytes", CacheGigabytes.ToString(System.Globalization.CultureInfo.InvariantCulture));
        builder.UseSetting("MovieStick:Transcode:HardwareAcceleration", "none");
        builder.UseSetting("MovieStick:Transcode:FfprobePath", FfprobePath);
        builder.UseSetting("MovieStick:AndroidAppPath", AndroidAppPath);
        builder.ConfigureServices(services =>
            services.AddHttpClient<JellyfinClient>().ConfigurePrimaryHttpMessageHandler(() => Jellyfin));
    }

    /// <summary>A client logged in as "mama" on a new device.</summary>
    public async Task<HttpClient> LoggedInClientAsync(string deviceId = "device-1")
    {
        var client = CreateClient();
        var response = await client.PostAsJsonAsync("/api/auth/login",
            new { deviceId, deviceName = "Tablet", username = "mama", password = "geheim" });
        response.EnsureSuccessStatusCode();
        var login = await response.Content.ReadFromJsonAsync<LoginBody>();
        client.DefaultRequestHeaders.Authorization = new("Bearer", login!.Token);
        return client;
    }

    public sealed record LoginBody(string Token, UserBody User);
    public sealed record UserBody(string Id, string Name);

    protected override void Dispose(bool disposing)
    {
        base.Dispose(disposing);
        try { Directory.Delete(root, recursive: true); } catch (IOException) { }
    }
}
