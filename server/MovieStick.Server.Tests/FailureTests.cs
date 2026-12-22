using System.Net;
using System.Net.Http.Json;
using System.Text.Json.Nodes;
using Microsoft.Extensions.DependencyInjection;
using MovieStick.Server.Data;

namespace MovieStick.Server.Tests;

/// <summary>What the app gets when Jellyfin fails or the account changes.</summary>
public class FailureTests
{
    private static async Task<string> ErrorOf(HttpResponseMessage response) =>
        (await response.Content.ReadFromJsonAsync<JsonObject>())!["error"]!.GetValue<string>();

    [Fact]
    public async Task ForbiddenAccountIsLoggedOut()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.ForbiddenTokens.Add(app.Jellyfin.ValidTokens.Single());

        var response = await client.GetAsync("/api/library/movies");
        Assert.Equal(HttpStatusCode.Unauthorized, response.StatusCode);
        Assert.Equal("jellyfin_session_ended", await ErrorOf(response));
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.GetAsync("/api/auth/me")).StatusCode);
    }

    [Fact]
    public async Task JellyfinDownIsUnavailable()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.Down = true;

        var response = await client.GetAsync("/api/library/movies");
        Assert.Equal(HttpStatusCode.BadGateway, response.StatusCode);
        Assert.Equal("jellyfin_unavailable", await ErrorOf(response));
        // Still logged in.
        app.Jellyfin.Down = false;
        Assert.Equal(HttpStatusCode.OK, (await client.GetAsync("/api/library/movies")).StatusCode);
    }

    [Fact]
    public async Task UnreadableAnswerIsUnavailable()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.HtmlInsteadOfJson = true;

        var response = await client.GetAsync("/api/library/movies");
        Assert.Equal(HttpStatusCode.BadGateway, response.StatusCode);
        Assert.Equal("jellyfin_unavailable", await ErrorOf(response));
    }

    [Fact]
    public async Task QuickConnectSwitchedOff()
    {
        using var app = new TestApp();
        app.Jellyfin.QuickConnectDisabled = true;
        var response = await app.CreateClient().PostAsJsonAsync("/api/auth/quickconnect", new { deviceId = "device-1", deviceName = "Tablet" });
        Assert.Equal(HttpStatusCode.Conflict, response.StatusCode);
        Assert.Equal("quick_connect_disabled", await ErrorOf(response));
    }

    [Fact]
    public async Task LoginWithAnotherAccountStartsTheDeviceOver()
    {
        using var app = new TestApp();
        await app.LoggedInClientAsync();
        var mamasJellyfinToken = app.Jellyfin.ValidTokens.Single();

        var response = await app.CreateClient().PostAsJsonAsync("/api/auth/login",
            new { deviceId = "device-1", deviceName = "Tablet", username = "papa", password = "geheim" });
        response.EnsureSuccessStatusCode();

        Assert.DoesNotContain(mamasJellyfinToken, app.Jellyfin.ValidTokens);
        using var scope = app.Services.CreateScope();
        var device = scope.ServiceProvider.GetRequiredService<MovieStickDb>().Devices.Single();
        Assert.Equal(FakeJellyfin.OtherUserId, device.JellyfinUserId);
    }

    [Fact]
    public async Task CachedImageIsNotShownToAnAccountThatCannotSeeTheItem()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var url = $"/api/library/items/{FakeJellyfin.MovieId}/image?tag=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        Assert.Equal(HttpStatusCode.OK, (await client.GetAsync(url)).StatusCode);

        app.Jellyfin.HiddenItems.Add(FakeJellyfin.MovieId);
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync(url)).StatusCode);
    }

    [Fact]
    public async Task CachedImageEndsWithTheSession()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var url = $"/api/library/items/{FakeJellyfin.MovieId}/image?tag=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        Assert.Equal(HttpStatusCode.OK, (await client.GetAsync(url)).StatusCode);

        app.Jellyfin.Revoke(app.Jellyfin.ValidTokens.Single());
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.GetAsync(url)).StatusCode);
    }

    [Fact]
    public async Task HtmlInsteadOfAnImageIsNotStored()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.HtmlInsteadOfJson = true;
        app.Jellyfin.HtmlOnlyForImages = true;

        var response = await client.GetAsync($"/api/library/items/{FakeJellyfin.MovieId}/image?tag=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        Assert.Equal(HttpStatusCode.BadGateway, response.StatusCode);
        Assert.False(Directory.Exists(Path.Combine(app.CachePath, "images")) && Directory.EnumerateFiles(Path.Combine(app.CachePath, "images")).Any());
    }

    [Fact]
    public async Task DeviceNameOfControlCharactersIsRejected()
    {
        using var app = new TestApp();
        var response = await app.CreateClient().PostAsJsonAsync("/api/auth/login",
            new { deviceId = "device-1", deviceName = "\u0007 ", username = "mama", password = "geheim" });
        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
        Assert.DoesNotContain(app.Jellyfin.Requests, r => r.PathAndQuery == "/Users/AuthenticateByName");
    }

    [Fact]
    public async Task HugeWidthIsCappedNotWrapped()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        await client.GetAsync($"/api/library/items/{FakeJellyfin.MovieId}/image?maxWidth=2147483647");
        Assert.Contains(app.Jellyfin.Requests, r => r.PathAndQuery.Contains("/Images/") && r.PathAndQuery.Contains("maxWidth=1920&"));
    }
}
