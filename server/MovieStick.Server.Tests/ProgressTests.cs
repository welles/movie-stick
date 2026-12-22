using System.Net;
using System.Net.Http.Json;
using System.Text.Json.Nodes;

namespace MovieStick.Server.Tests;

public class ProgressTests
{
    private static readonly DateTimeOffset Morning = new(2026, 12, 1, 9, 0, 0, TimeSpan.Zero);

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
    public async Task WatchedIsMirroredToJellyfin()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        // At the end of a title the app sets watched and position 0 (spec 3.5).
        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 0, played = true, updatedAt = Morning });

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
    public async Task OldStateSentAgainDoesNotUndoMarkAsUnwatched()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var watched = new { itemId = FakeJellyfin.MovieId, positionSeconds = 0, played = true, updatedAt = Morning };
        await SyncAsync(client, watched);

        // At home someone marks it unwatched: Jellyfin clears its date.
        app.Jellyfin.UserData[FakeJellyfin.MovieId] = new JsonObject { ["Played"] = false, ["PlaybackPositionTicks"] = 0L };
        var result = await SyncAsync(client, watched);

        Assert.Equal("jellyfin", result.Single()!["source"]!.GetValue<string>());
        Assert.False(result.Single()!["played"]!.GetValue<bool>());
        Assert.False(app.Jellyfin.UserData[FakeJellyfin.MovieId]["Played"]!.GetValue<bool>());
    }

    [Fact]
    public async Task FutureTimesAreCappedAndInvalidEntriesRejected()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 60, played = false, updatedAt = DateTimeOffset.UtcNow.AddHours(12) });
        Assert.True(result.Single()!["updatedAt"]!.GetValue<DateTimeOffset>() <= DateTimeOffset.UtcNow);

        // Far ahead (a week) next to a normal entry: both are taken, the far one as "now".
        var mixed = await SyncAsync(client,
            new { itemId = FakeJellyfin.MovieId, positionSeconds = 120, played = false, updatedAt = DateTimeOffset.UtcNow.AddDays(7) },
            new { itemId = FakeJellyfin.SecondMovieId, positionSeconds = 30, played = false, updatedAt = Morning });
        Assert.Equal(2, mixed.Count);
        Assert.All(mixed, r => Assert.True(r!["updatedAt"]!.GetValue<DateTimeOffset>() <= DateTimeOffset.UtcNow));

        var missingTime = await client.PostAsJsonAsync("/api/progress", new { items = new[] { new { itemId = FakeJellyfin.MovieId, positionSeconds = 60, played = false } } });
        Assert.Equal(HttpStatusCode.BadRequest, missingTime.StatusCode);
        var nullEntry = await client.PostAsync("/api/progress", new StringContent("""{"items":[null]}""", System.Text.Encoding.UTF8, "application/json"));
        Assert.Equal(HttpStatusCode.BadRequest, nullEntry.StatusCode);
    }

    [Fact]
    public async Task FutureStateSentAgainDoesNotBeatLaterPlaybackInJellyfin()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        // The tablet's clock is twelve hours ahead.
        var ahead = new { itemId = FakeJellyfin.MovieId, positionSeconds = 60, played = false, updatedAt = DateTimeOffset.UtcNow.AddHours(12) };
        await SyncAsync(client, ahead);

        // Then someone watches on at home on the TV.
        app.Jellyfin.UserData[FakeJellyfin.MovieId] = JellyfinState(4000, false, DateTimeOffset.UtcNow);
        var result = await SyncAsync(client, ahead);

        Assert.Equal("jellyfin", result.Single()!["source"]!.GetValue<string>());
        Assert.Equal(4000, app.Jellyfin.UserData[FakeJellyfin.MovieId]["PlaybackPositionTicks"]!.GetValue<long>() / TimeSpan.TicksPerSecond);
    }

    [Fact]
    public async Task CorrectedClockDoesNotLoseLaterProgress()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        // Twenty hours ahead first, then the clock is corrected and the film watched on.
        await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 600, played = false, updatedAt = DateTimeOffset.UtcNow.AddHours(20) });
        await Task.Delay(50);
        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 2400, played = false, updatedAt = DateTimeOffset.UtcNow });

        Assert.Equal("app", result.Single()!["source"]!.GetValue<string>());
        Assert.Equal(2400, app.Jellyfin.UserData[FakeJellyfin.MovieId]["PlaybackPositionTicks"]!.GetValue<long>() / TimeSpan.TicksPerSecond);
    }

    [Fact]
    public async Task SameStateSentAgainIsSame()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var watched = new { itemId = FakeJellyfin.MovieId, positionSeconds = 0, played = true, updatedAt = Morning };
        await SyncAsync(client, watched);
        var again = await SyncAsync(client, watched);
        Assert.Equal("same", again.Single()!["source"]!.GetValue<string>());
    }

    [Fact]
    public async Task WatchingAgainKeepsTitleWatched()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        app.Jellyfin.UserData[FakeJellyfin.MovieId] = JellyfinState(0, true, Morning.AddDays(-300));
        // The app keeps "watched" while watching it again, with a position (as Jellyfin does).
        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 1200, played = true, updatedAt = Morning });
        Assert.True(result.Single()!["played"]!.GetValue<bool>());
        Assert.True(app.Jellyfin.UserData[FakeJellyfin.MovieId]["Played"]!.GetValue<bool>());
        Assert.Equal(1200, app.Jellyfin.UserData[FakeJellyfin.MovieId]["PlaybackPositionTicks"]!.GetValue<long>() / TimeSpan.TicksPerSecond);

        // Watched on: the position moves on, still watched.
        var later = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 2400, played = true, updatedAt = Morning.AddMinutes(30) });
        Assert.Equal(2400, later.Single()!["positionSeconds"]!.GetValue<long>());
        Assert.Equal(2400, app.Jellyfin.UserData[FakeJellyfin.MovieId]["PlaybackPositionTicks"]!.GetValue<long>() / TimeSpan.TicksPerSecond);
        var again = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 2400, played = true, updatedAt = Morning.AddMinutes(30) });
        Assert.Equal("same", again.Single()!["source"]!.GetValue<string>());

        // An explicit "unwatched" from the app clears it, also when the film was started again since.
        await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 600, played = false, updatedAt = Morning.AddHours(1), markedUnwatched = true });
        Assert.False(app.Jellyfin.UserData[FakeJellyfin.MovieId]["Played"]!.GetValue<bool>());
    }

    [Theory]
    [InlineData(false)]
    [InlineData(true)]
    public async Task AdoptedStateSentBackDoesNotUndoMarkAsUnwatched(bool adoptedThroughGet)
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var finishedOnTv = Morning.AddHours(2);
        app.Jellyfin.UserData[FakeJellyfin.MovieId] = JellyfinState(0, true, finishedOnTv);

        // The app takes Jellyfin's state, with Jellyfin's time.
        if (adoptedThroughGet)
            await client.GetFromJsonAsync<JsonArray>($"/api/progress?ids={FakeJellyfin.MovieId}");
        else
            await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 600, played = false, updatedAt = Morning });

        // At home it is marked unwatched (Jellyfin clears its date), then the app sends the adopted state back.
        app.Jellyfin.UserData[FakeJellyfin.MovieId] = new JsonObject { ["Played"] = false, ["PlaybackPositionTicks"] = 0L };
        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 0, played = true, updatedAt = finishedOnTv });

        Assert.Equal("jellyfin", result.Single()!["source"]!.GetValue<string>());
        Assert.False(app.Jellyfin.UserData[FakeJellyfin.MovieId]["Played"]!.GetValue<bool>());
    }

    [Fact]
    public async Task RewatchStartedWithoutKnowingWatchedKeepsItWatched()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        // Finished on the TV last year; the tablet never took that state and starts the film offline.
        app.Jellyfin.UserData[FakeJellyfin.MovieId] = JellyfinState(0, true, Morning.AddDays(-300));
        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 1200, played = false, updatedAt = Morning });

        Assert.True(result.Single()!["played"]!.GetValue<bool>());
        Assert.True(app.Jellyfin.UserData[FakeJellyfin.MovieId]["Played"]!.GetValue<bool>());
        Assert.Equal(1200, app.Jellyfin.UserData[FakeJellyfin.MovieId]["PlaybackPositionTicks"]!.GetValue<long>() / TimeSpan.TicksPerSecond);
    }

    [Fact]
    public async Task CappedTimeHandedBackIsKnown()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 0, played = true, updatedAt = DateTimeOffset.UtcNow.AddHours(12) });
        var handedBack = result.Single()!["updatedAt"]!.GetValue<DateTimeOffset>();
        Assert.Equal(0, handedBack.UtcTicks % TimeSpan.TicksPerMillisecond);

        app.Jellyfin.UserData[FakeJellyfin.MovieId] = new JsonObject { ["Played"] = false, ["PlaybackPositionTicks"] = 0L };
        var again = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 0, played = true, updatedAt = handedBack });
        Assert.Equal("jellyfin", again.Single()!["source"]!.GetValue<string>());
        Assert.False(app.Jellyfin.UserData[FakeJellyfin.MovieId]["Played"]!.GetValue<bool>());
    }

    [Fact]
    public async Task AbsurdPositionsAreRejected()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var response = await client.PostAsJsonAsync("/api/progress", new { items = new[] { new { itemId = FakeJellyfin.MovieId, positionSeconds = 1_000_000_000_000L, played = false, updatedAt = Morning } } });
        Assert.Equal(HttpStatusCode.BadRequest, response.StatusCode);
    }

    [Fact]
    public async Task TitlesWithTimesBefore2020AreLeftOutAndTheRestSyncs()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var result = await SyncAsync(client,
            new { itemId = FakeJellyfin.MovieId, positionSeconds = 60, played = false, updatedAt = new DateTimeOffset(1970, 1, 1, 0, 1, 0, TimeSpan.Zero) },
            new { itemId = FakeJellyfin.SecondMovieId, positionSeconds = 30, played = false, updatedAt = Morning });
        Assert.Equal([FakeJellyfin.SecondMovieId], result.Select(r => r!["itemId"]!.GetValue<string>()));
    }

    [Fact]
    public async Task AdoptedTimeWithSubMillisecondsIsRecognisedInMilliseconds()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var finished = new DateTimeOffset(2026, 12, 1, 11, 0, 0, TimeSpan.Zero).AddTicks(1_234_567);
        app.Jellyfin.UserData[FakeJellyfin.MovieId] = JellyfinState(0, true, finished);
        var adopted = (await client.GetFromJsonAsync<JsonArray>($"/api/progress?ids={FakeJellyfin.MovieId}"))!.Single()!;
        var handedOut = adopted["updatedAt"]!.GetValue<DateTimeOffset>();
        Assert.Equal(0, handedOut.UtcTicks % TimeSpan.TicksPerMillisecond);

        app.Jellyfin.UserData[FakeJellyfin.MovieId] = new JsonObject { ["Played"] = false, ["PlaybackPositionTicks"] = 0L };
        var result = await SyncAsync(client, new { itemId = FakeJellyfin.MovieId, positionSeconds = 0, played = true, updatedAt = handedOut });
        Assert.Equal("jellyfin", result.Single()!["source"]!.GetValue<string>());
        Assert.False(app.Jellyfin.UserData[FakeJellyfin.MovieId]["Played"]!.GetValue<bool>());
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
