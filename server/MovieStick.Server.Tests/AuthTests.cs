using System.Net;
using System.Net.Http.Json;
using System.Text.Json.Nodes;
using Microsoft.Extensions.DependencyInjection;
using MovieStick.Server.Data;
using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Tests;

public class AuthTests
{
    [Fact]
    public async Task LoginWithPasswordGivesDeviceToken()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();

        var me = await client.GetFromJsonAsync<JsonObject>("/api/auth/me");
        Assert.Equal("mama", me!["user"]!["name"]!.GetValue<string>());
        Assert.Equal("Tablet", me["deviceName"]!.GetValue<string>());

        // The token is stored only as a hash; Jellyfin's token is kept for the calls on the device's behalf.
        using var scope = app.Services.CreateScope();
        var device = scope.ServiceProvider.GetRequiredService<MovieStickDb>().Devices.Single();
        Assert.Equal(64, device.TokenHash.Length);
        Assert.DoesNotContain(device.TokenHash, client.DefaultRequestHeaders.Authorization!.Parameter!);
        Assert.Equal(FakeJellyfin.UserId, device.JellyfinUserId);
        Assert.StartsWith("jf-token-", device.JellyfinToken);
    }

    [Fact]
    public async Task LoginSendsTheDeviceToJellyfin()
    {
        using var app = new TestApp();
        var client = app.CreateClient();
        await client.PostAsJsonAsync("/api/auth/login",
            new { deviceId = "abc-123", deviceName = "Redmi Pad \"Pro\"", username = "mama", password = "geheim" });

        var auth = app.Jellyfin.Requests.Single(r => r.PathAndQuery == "/Users/AuthenticateByName").Authorization!;
        Assert.Contains("Client=\"Movie%20Stick\"", auth);
        Assert.Contains("Device=\"Redmi%20Pad%20%22Pro%22\"", auth);
        Assert.Contains("DeviceId=\"abc-123\"", auth);
    }

    [Fact]
    public async Task WrongPasswordIsRejected()
    {
        using var app = new TestApp();
        var response = await app.CreateClient().PostAsJsonAsync("/api/auth/login",
            new { deviceId = "device-1", deviceName = "Tablet", username = "mama", password = "falsch" });
        Assert.Equal(HttpStatusCode.Unauthorized, response.StatusCode);
        Assert.Equal("invalid_credentials", (await response.Content.ReadFromJsonAsync<JsonObject>())!["error"]!.GetValue<string>());
    }

    [Fact]
    public async Task InvalidDeviceIdIsRejected()
    {
        using var app = new TestApp();
        var response = await app.CreateClient().PostAsJsonAsync("/api/auth/login",
            new { deviceId = "../etc", deviceName = "Tablet", username = "mama", password = "geheim" });
        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
    }

    [Fact]
    public async Task ApiNeedsDeviceToken()
    {
        using var app = new TestApp();
        var client = app.CreateClient();
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.GetAsync("/api/library/movies")).StatusCode);

        client.DefaultRequestHeaders.Authorization = new("Bearer", "made-up");
        var response = await client.GetAsync("/api/library/movies");
        Assert.Equal(HttpStatusCode.Unauthorized, response.StatusCode);
        Assert.Equal("not_logged_in", (await response.Content.ReadFromJsonAsync<JsonObject>())!["error"]!.GetValue<string>());
    }

    [Fact]
    public async Task NewLoginReplacesTheOldTokenOfTheDevice()
    {
        using var app = new TestApp();
        var first = await app.LoggedInClientAsync();
        var second = await app.LoggedInClientAsync();
        Assert.Equal(HttpStatusCode.Unauthorized, (await first.GetAsync("/api/auth/me")).StatusCode);
        Assert.Equal(HttpStatusCode.OK, (await second.GetAsync("/api/auth/me")).StatusCode);
    }

    [Fact]
    public async Task QuickConnectWaitsForConfirmation()
    {
        using var app = new TestApp();
        var client = app.CreateClient();
        var start = await (await client.PostAsJsonAsync("/api/auth/quickconnect", new { deviceId = "device-1", deviceName = "Tablet" }))
            .Content.ReadFromJsonAsync<JsonObject>();
        Assert.Equal("123456", start!["code"]!.GetValue<string>());
        Assert.DoesNotContain("qc-secret", start.ToJsonString());
        var id = start["id"]!.GetValue<string>();

        var pending = await client.GetFromJsonAsync<JsonObject>($"/api/auth/quickconnect/{id}");
        Assert.Equal("pending", pending!["status"]!.GetValue<string>());

        app.Jellyfin.QuickConnectConfirmed = true;
        var done = await client.GetFromJsonAsync<JsonObject>($"/api/auth/quickconnect/{id}");
        Assert.Equal("authenticated", done!["status"]!.GetValue<string>());
        Assert.Equal("mama", done["user"]!["name"]!.GetValue<string>());

        client.DefaultRequestHeaders.Authorization = new("Bearer", done["token"]!.GetValue<string>());
        Assert.Equal(HttpStatusCode.OK, (await client.GetAsync("/api/auth/me")).StatusCode);

        // A used request is gone.
        var again = await client.GetFromJsonAsync<JsonObject>($"/api/auth/quickconnect/{id}");
        Assert.Equal("expired", again!["status"]!.GetValue<string>());
    }

    [Fact]
    public async Task UnknownQuickConnectRequestIsExpired()
    {
        using var app = new TestApp();
        var state = await app.CreateClient().GetFromJsonAsync<JsonObject>("/api/auth/quickconnect/nope");
        Assert.Equal("expired", state!["status"]!.GetValue<string>());
    }

    [Fact]
    public async Task LogoutEndsTheJellyfinSessionAndForgetsTheDevice()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        Assert.Equal(HttpStatusCode.NoContent, (await client.PostAsync("/api/auth/logout", null)).StatusCode);
        Assert.Empty(app.Jellyfin.ValidTokens);
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.GetAsync("/api/auth/me")).StatusCode);
    }

    [Fact]
    public async Task LogoutForgetsTheDeviceEvenWhenJellyfinHangs()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.LogoutTimesOut = true;
        Assert.Equal(HttpStatusCode.NoContent, (await client.PostAsync("/api/auth/logout", null)).StatusCode);
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.GetAsync("/api/auth/me")).StatusCode);
    }

    [Fact]
    public async Task DeviceRemovedInJellyfinIsLoggedOut()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.Revoke(app.Jellyfin.ValidTokens.Single());

        var response = await client.GetAsync("/api/library/movies");
        Assert.Equal(HttpStatusCode.Unauthorized, response.StatusCode);
        Assert.Equal("jellyfin_session_ended", (await response.Content.ReadFromJsonAsync<JsonObject>())!["error"]!.GetValue<string>());
        Assert.Equal(HttpStatusCode.Unauthorized, (await client.GetAsync("/api/auth/me")).StatusCode);
    }

    [Fact]
    public async Task LoginAttemptsAreLimited()
    {
        using var app = new TestApp { LoginAttemptsPerMinute = 2 };
        var client = app.CreateClient();
        var body = new { deviceId = "device-1", deviceName = "Tablet", username = "mama", password = "falsch" };
        await client.PostAsJsonAsync("/api/auth/login", body);
        await client.PostAsJsonAsync("/api/auth/login", body);
        var third = await client.PostAsJsonAsync("/api/auth/login", body);
        Assert.Equal(HttpStatusCode.TooManyRequests, third.StatusCode);
    }

    [Fact]
    public void HeaderValuesAreUrlEncoded()
    {
        var header = JellyfinClient.AuthorizationHeader(new JellyfinDevice("id-1", "Gerät", "tok"));
        Assert.Contains("Device=\"Ger%C3%A4t\"", header);
        Assert.Contains("Token=\"tok\"", header);
    }
}
