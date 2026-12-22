using System.Net;
using System.Net.Http.Json;
using System.Text.Json.Nodes;

namespace MovieStick.Server.Tests;

public class ProgressTests
{
    private static readonly DateTimeOffset Morning = new(2027, 1, 5, 9, 0, 0, TimeSpan.Zero);

    private static JsonObject JellyfinState(long seconds, bool played, DateTimeOffset at) => new()
    {
        ["Played"] = played,
        ["PlaybackPositionTicks"] = seconds * TimeSpan.TicksPerSecond,
        ["LastPlayedDate"] = at.ToString("O"),
    };

    private static async Task<JsonArray> SyncAsync(HttpClient client, params object[] items)
    {
        var response = await client.PostAsJsonAsync("/api/progress", new { items });
        response.EnsureSuccessStatusCode();
        return (await response.Content.ReadFromJsonAsync<JsonArray>())!;
    }

    [Fact]
    public async Task NewerOnTheDeviceGoesToJellyfin()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.UserData[FakeJellyfin.MovieId] = JellyfinState(600, false, Morning);

        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 3000, played = false, updatedAt = Morning.AddHours(5) });

        Assert.Equal("app", result.Single()!["source"]!.GetValue<string>());
        var stored = app.Jellyfin.UserData[FakeJellyfin.MovieId];
        Assert.Equal(3000 * TimeSpan.TicksPerSecond, stored["PlaybackPositionTicks"]!.GetValue<long>());
        Assert.Equal(Morning.AddHours(5), DateTimeOffset.Parse(stored["LastPlayedDate"]!.GetValue<string>()));
    }

    [Fact]
    public async Task NewerInJellyfinGoesToTheDevice()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        // Watched on at home on the TV in the evening.
        app.Jellyfin.UserData[FakeJellyfin.MovieId] = JellyfinState(5000, false, Morning.AddHours(12));

        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 3000, played = false, updatedAt = Morning });

        var state = result.Single()!;
        Assert.Equal("jellyfin", state["source"]!.GetValue<string>());
        Assert.Equal(5000, state["positionSeconds"]!.GetValue<long>());
        Assert.DoesNotContain(app.Jellyfin.Requests, r => r.Method == HttpMethod.Post && r.PathAndQuery.StartsWith("/UserItems/"));
    }

    [Fact]
    public async Task WatchedStartsFromTheBeginningNextTime()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 8800, played = true, updatedAt = Morning });

        Assert.Equal(0, result.Single()!["positionSeconds"]!.GetValue<long>());
        Assert.True(app.Jellyfin.UserData[FakeJellyfin.MovieId]["Played"]!.GetValue<bool>());
        Assert.Equal(0, app.Jellyfin.UserData[FakeJellyfin.MovieId]["PlaybackPositionTicks"]!.GetValue<long>());
    }

    [Fact]
    public async Task TitlesTheAccountCannotSeeAreLeftOut()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.HiddenItems.Add(FakeJellyfin.SecondMovieId);
        var result = await SyncAsync(client,
            new { itemId = FakeJellyfin.MovieId, positionSeconds = 60, played = false, updatedAt = Morning },
            new { itemId = FakeJellyfin.SecondMovieId, positionSeconds = 60, played = false, updatedAt = Morning });
        Assert.Equal([FakeJellyfin.MovieId], result.Select(r => r!["itemId"]!.GetValue<string>()));
    }

    [Fact]
    public async Task ReadsSeveralTitlesAtOnce()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.UserData[FakeJellyfin.SecondMovieId] = JellyfinState(0, true, Morning);

        var states = await client.GetFromJsonAsync<JsonArray>($"/api/progress?ids={FakeJellyfin.MovieId},{FakeJellyfin.SecondMovieId}");
        Assert.Equal(2, states!.Count);
        Assert.True(states.Single(s => s!["itemId"]!.GetValue<string>() == FakeJellyfin.SecondMovieId)!["played"]!.GetValue<bool>());

        Assert.Equal(HttpStatusCode.BadRequest, (await client.GetAsync("/api/progress?ids=nope")).StatusCode);
        Assert.Equal(HttpStatusCode.Unauthorized, (await app.CreateClient().GetAsync($"/api/progress?ids={FakeJellyfin.MovieId}")).StatusCode);
    }
}
