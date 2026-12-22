using System.Net;
using System.Net.Http.Headers;
using System.Net.Http.Json;
using System.Security.Cryptography;
using System.Text.Json.Nodes;
using Microsoft.Extensions.DependencyInjection;
using MovieStick.Server.Data;
using MovieStick.Server.Jobs;

namespace MovieStick.Server.Tests;

/// <summary>Choosing, transcoding (libx265 in software) and downloading, against the fake Jellyfin.</summary>
public class JobTests
{
    private static readonly TimeSpan Wait = TimeSpan.FromMinutes(2);

    private static async Task<TestApp> AppAsync(double cacheGigabytes = 500)
    {
        var app = new TestApp { CacheGigabytes = cacheGigabytes };
        app.Jellyfin.MediaPath = await TestMedia.MovieAsync();
        return app;
    }

    private static Task<HttpResponseMessage> ChooseAsync(HttpClient client, string itemId, string quality = "small", string languages = "de") =>
        client.PostAsJsonAsync("/api/jobs", new { itemId, quality, languages });

    private static async Task<JsonArray> JobsAsync(HttpClient client) => (await client.GetFromJsonAsync<JsonArray>("/api/jobs"))!;

    [Fact]
    public async Task MovieIsTranscodedAndCanBeDownloaded()
    {
        using var app = await AppAsync();
        var client = await app.LoggedInClientAsync();

        var created = await (await ChooseAsync(client, FakeJellyfin.MovieId)).Content.ReadFromJsonAsync<JsonObject>();
        Assert.Single(created!["created"]!.AsArray());
        Assert.True(created["estimatedBytes"]!.GetValue<long>() > 0);

        await app.Queue.WaitUntilIdleAsync(Wait);
        var job = (await JobsAsync(client)).Single()!;
        Assert.Equal("ready", job["state"]!.GetValue<string>());
        Assert.Equal("Das Boot", job["name"]!.GetValue<string>());
        Assert.False(job["bytesAreEstimate"]!.GetValue<bool>());
        var variantId = job["variantId"]!.GetValue<string>();
        var size = job["bytes"]!.GetValue<long>();

        // Whole file, then the second half as a resumed download.
        var file = await client.GetByteArrayAsync($"/api/variants/{variantId}/file");
        Assert.Equal(size, file.Length);
        using var range = new HttpRequestMessage(HttpMethod.Get, $"/api/variants/{variantId}/file");
        range.Headers.Range = new RangeHeaderValue(size / 2, null);
        var partial = await client.SendAsync(range);
        Assert.Equal(HttpStatusCode.PartialContent, partial.StatusCode);
        Assert.Equal(size - size / 2, (await partial.Content.ReadAsByteArrayAsync()).Length);

        var item = await client.GetFromJsonAsync<JsonObject>($"/api/variants/{variantId}/item");
        Assert.Equal(1, item!["formatVersion"]!.GetValue<int>());
        Assert.Equal("Das Boot", item["item"]!["name"]!.GetValue<string>());
        Assert.Equal(Convert.ToHexStringLower(SHA256.HashData(file)), item["sha256"]!.GetValue<string>());
        Assert.Equal(["Deutsch", "Deutsch – Audiodeskription"], item["tracks"]!["audio"]!.AsArray().Select(a => a!["title"]!.GetValue<string>()));

        var downloaded = await client.PostAsync($"/api/jobs/{job["id"]}/downloaded", null);
        Assert.Equal("downloaded", (await downloaded.Content.ReadFromJsonAsync<JsonObject>())!["state"]!.GetValue<string>());
    }

    [Fact]
    public async Task SeasonAndCollectionBecomeOneJobPerFile()
    {
        using var app = await AppAsync();
        var client = await app.LoggedInClientAsync();

        var estimate = await client.GetFromJsonAsync<JsonObject>($"/api/jobs/estimate?itemId={FakeJellyfin.Season1Id}&quality=small&languages=de");
        Assert.Equal(2, estimate!["count"]!.GetValue<int>());
        Assert.Equal(0, estimate["alreadyOnDevice"]!.GetValue<int>());

        var season = await (await ChooseAsync(client, FakeJellyfin.Season1Id)).Content.ReadFromJsonAsync<JsonObject>();
        Assert.Equal(2, season!["created"]!.AsArray().Count);
        Assert.Equal([1, 2], season["created"]!.AsArray().Select(j => j!["episodeNumber"]!.GetValue<int>()));
        Assert.Equal("Babylon Berlin", season["created"]![0]!["seriesName"]!.GetValue<string>());

        // The collection's first movie is new, ...
        var collection = await (await ChooseAsync(client, FakeJellyfin.CollectionId)).Content.ReadFromJsonAsync<JsonObject>();
        Assert.Equal(2, collection!["created"]!.AsArray().Count);
        // ... chosen again, everything is skipped.
        var again = await (await ChooseAsync(client, FakeJellyfin.CollectionId)).Content.ReadFromJsonAsync<JsonObject>();
        Assert.Empty(again!["created"]!.AsArray());
        Assert.Equal(2, again["skipped"]!.GetValue<int>());

        var series = await ChooseAsync(client, FakeJellyfin.SeriesId);
        Assert.Equal(HttpStatusCode.BadRequest, series.StatusCode);
        var invalid = await ChooseAsync(client, FakeJellyfin.MovieId, quality: "ultra");
        Assert.Equal(HttpStatusCode.BadRequest, invalid.StatusCode);

        await app.Queue.WaitUntilIdleAsync(Wait);
        var collectionJob = (await JobsAsync(client)).First(j => j!["sourceItemId"]!.GetValue<string>() == FakeJellyfin.CollectionId)!;
        var item = await client.GetFromJsonAsync<JsonObject>($"/api/variants/{collectionJob["variantId"]}/item");
        Assert.Equal("Boot Filmreihe", item!["collections"]![0]!["name"]!.GetValue<string>());
    }

    [Fact]
    public async Task SameChoiceOnTwoDevicesIsTranscodedOnce()
    {
        using var app = await AppAsync();
        var tablet = await app.LoggedInClientAsync("tablet");
        var phone = await app.LoggedInClientAsync("phone");
        await ChooseAsync(tablet, FakeJellyfin.MovieId);
        await ChooseAsync(phone, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);

        var tabletJob = (await JobsAsync(tablet)).Single()!;
        var phoneJob = (await JobsAsync(phone)).Single()!;
        Assert.Equal(tabletJob["variantId"]!.GetValue<string>(), phoneJob["variantId"]!.GetValue<string>());
        using var scope = app.Services.CreateScope();
        Assert.Single(scope.ServiceProvider.GetRequiredService<MovieStickDb>().Variants);
    }

    [Fact]
    public async Task OnlyDevicesWithAJobGetTheFile()
    {
        using var app = await AppAsync();
        var tablet = await app.LoggedInClientAsync("tablet");
        var phone = await app.LoggedInClientAsync("phone");
        await ChooseAsync(tablet, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        var variantId = (await JobsAsync(tablet)).Single()!["variantId"]!.GetValue<string>();

        Assert.Equal(HttpStatusCode.NotFound, (await phone.GetAsync($"/api/variants/{variantId}/file")).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await phone.GetAsync($"/api/variants/{variantId}/item")).StatusCode);
    }

    [Fact]
    public async Task CancellingAQueuedJobForgetsItsFile()
    {
        using var app = await AppAsync();
        var client = await app.LoggedInClientAsync();
        // Season 1 has two episodes; the second waits while the first is transcoded.
        await ChooseAsync(client, FakeJellyfin.Season1Id);
        var jobs = await JobsAsync(client);
        foreach (var job in jobs) Assert.Equal(HttpStatusCode.NoContent, (await client.DeleteAsync($"/api/jobs/{job!["id"]}")).StatusCode);

        await app.Queue.WaitUntilIdleAsync(Wait);
        Assert.Empty(await JobsAsync(client));
        using var scope = app.Services.CreateScope();
        Assert.Empty(scope.ServiceProvider.GetRequiredService<MovieStickDb>().Variants);
    }

    [Fact]
    public async Task MissingFileFailsAndCanBeRetried()
    {
        using var app = await AppAsync();
        app.Jellyfin.BrokenItemId = FakeJellyfin.MovieId;
        var client = await app.LoggedInClientAsync();
        await ChooseAsync(client, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);

        var job = (await JobsAsync(client)).Single()!;
        Assert.Equal("failed", job["state"]!.GetValue<string>());
        // A short reason for the app; paths and ffprobe's output stay in the log.
        Assert.Equal("Die Quelldatei ist nicht lesbar.", job["error"]!.GetValue<string>());

        // Meanwhile the file is back in Jellyfin (fixed or replaced): the retry uses its path as Jellyfin has it now.
        app.Jellyfin.BrokenItemId = null;
        var retried = await client.PostAsync($"/api/jobs/{job["id"]}/retry", null);
        Assert.Equal("queued", (await retried.Content.ReadFromJsonAsync<JsonObject>())!["state"]!.GetValue<string>());
        await app.Queue.WaitUntilIdleAsync(Wait);
        Assert.Equal("ready", (await JobsAsync(client)).Single()!["state"]!.GetValue<string>());
    }

    [Fact]
    public async Task RemovedFromTheStickCanBeChosenAgain()
    {
        using var app = await AppAsync();
        var client = await app.LoggedInClientAsync();
        await ChooseAsync(client, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        var job = (await JobsAsync(client)).Single()!;
        await client.PostAsync($"/api/jobs/{job["id"]}/downloaded", null);

        var removed = await client.PostAsJsonAsync("/api/stick/removed", new { itemIds = new[] { FakeJellyfin.MovieId } });
        Assert.Equal(1, (await removed.Content.ReadFromJsonAsync<JsonObject>())!["removed"]!.GetValue<int>());
        var again = await (await ChooseAsync(client, FakeJellyfin.MovieId)).Content.ReadFromJsonAsync<JsonObject>();
        Assert.Single(again!["created"]!.AsArray());
        // Still in the cache: ready at once.
        Assert.Equal("ready", again["created"]![0]!["state"]!.GetValue<string>());
    }

    [Fact]
    public async Task DownloadedFilesLeaveAFullCacheFirst()
    {
        using var app = await AppAsync(cacheGigabytes: 0.000_001); // 1 kB: every file is too much
        var client = await app.LoggedInClientAsync();
        await ChooseAsync(client, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        var first = (await JobsAsync(client)).Single()!;
        await client.PostAsync($"/api/jobs/{first["id"]}/downloaded", null);

        // The next file pushes the downloaded one out; the one still waiting for its download stays.
        await ChooseAsync(client, FakeJellyfin.SecondMovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        using var scope = app.Services.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<MovieStickDb>();
        var second = db.Variants.Single(v => v.ItemId == FakeJellyfin.SecondMovieId);
        Assert.True(File.Exists(second.FilePath));
        // The first keeps its variant (for its name in the job list), without file.
        var firstVariant = db.Variants.Single(v => v.ItemId == FakeJellyfin.MovieId);
        Assert.Equal(VariantState.Queued, firstVariant.State);
        Assert.Null(firstVariant.FilePath);
        Assert.Single(Directory.GetFiles(Path.Combine(app.CachePath, "files")));
        var listed = (await JobsAsync(client)).Single(j => j!["itemId"]!.GetValue<string>() == FakeJellyfin.MovieId)!;
        Assert.Equal(("downloaded", "Das Boot"), (listed["state"]!.GetValue<string>(), listed["name"]!.GetValue<string>()));
    }

    [Fact]
    public async Task LostFileIsMadeAgain()
    {
        using var app = await AppAsync();
        var client = await app.LoggedInClientAsync();
        await ChooseAsync(client, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        var variantId = (await JobsAsync(client)).Single()!["variantId"]!.GetValue<string>();
        foreach (var file in Directory.GetFiles(Path.Combine(app.CachePath, "files"))) File.Delete(file);

        var response = await client.GetAsync($"/api/variants/{variantId}/file");
        Assert.Equal(HttpStatusCode.Conflict, response.StatusCode);
        await app.Queue.WaitUntilIdleAsync(Wait);
        Assert.Equal(HttpStatusCode.OK, (await client.GetAsync($"/api/variants/{variantId}/file")).StatusCode);
    }

    [Fact]
    public async Task LostFileOfADownloadedJobIsMadeAgainWhenAskedFor()
    {
        using var app = await AppAsync();
        var client = await app.LoggedInClientAsync();
        await ChooseAsync(client, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        var job = (await JobsAsync(client)).Single()!;
        await client.PostAsync($"/api/jobs/{job["id"]}/downloaded", null);
        foreach (var file in Directory.GetFiles(Path.Combine(app.CachePath, "files"))) File.Delete(file);

        var variantId = job["variantId"]!.GetValue<string>();
        Assert.Equal(HttpStatusCode.Conflict, (await client.GetAsync($"/api/variants/{variantId}/file")).StatusCode);
        await app.Queue.WaitUntilIdleAsync(Wait);
        Assert.Equal(HttpStatusCode.OK, (await client.GetAsync($"/api/variants/{variantId}/file")).StatusCode);
    }

    [Fact]
    public async Task EvictedFileOfADownloadedJobIsMadeAgainWhenAskedFor()
    {
        using var app = await AppAsync(cacheGigabytes: 0.000_001);
        var client = await app.LoggedInClientAsync();
        await ChooseAsync(client, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        var job = (await JobsAsync(client)).Single()!;
        await client.PostAsync($"/api/jobs/{job["id"]}/downloaded", null);
        await ChooseAsync(client, FakeJellyfin.SecondMovieId); // evicts the first file
        await app.Queue.WaitUntilIdleAsync(Wait);

        var variantId = job["variantId"]!.GetValue<string>();
        Assert.Equal(HttpStatusCode.Conflict, (await client.GetAsync($"/api/variants/{variantId}/file")).StatusCode);
        await app.Queue.WaitUntilIdleAsync(Wait);
        Assert.Equal(HttpStatusCode.OK, (await client.GetAsync($"/api/variants/{variantId}/file")).StatusCode);
    }

    [Fact]
    public async Task UnexpectedErrorFailsTheFileInsteadOfLeavingItStuck()
    {
        var app = new TestApp { FfprobePath = "/nonexistent/ffprobe" };
        using var _ = app;
        app.Jellyfin.MediaPath = await TestMedia.MovieAsync();
        var client = await app.LoggedInClientAsync();
        await ChooseAsync(client, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        var job = (await JobsAsync(client)).Single()!;
        Assert.Equal("failed", job["state"]!.GetValue<string>());
        Assert.False(string.IsNullOrEmpty(job["error"]!.GetValue<string>()));
    }

    [Fact]
    public async Task DoubleTapCreatesOneJob()
    {
        using var app = await AppAsync();
        var tablet = await app.LoggedInClientAsync("tablet");
        var phone = await app.LoggedInClientAsync("phone");
        var responses = await Task.WhenAll(
            ChooseAsync(tablet, FakeJellyfin.CollectionId), ChooseAsync(tablet, FakeJellyfin.CollectionId),
            ChooseAsync(phone, FakeJellyfin.CollectionId), ChooseAsync(phone, FakeJellyfin.CollectionId));
        Assert.All(responses, r => Assert.Equal(HttpStatusCode.OK, r.StatusCode));
        Assert.Equal(2, (await JobsAsync(tablet)).Count);
        Assert.Equal(2, (await JobsAsync(phone)).Count);
        using var scope = app.Services.CreateScope();
        Assert.Equal(2, scope.ServiceProvider.GetRequiredService<MovieStickDb>().Variants.Count());
    }

    [Fact]
    public async Task InvalidRequestsAreRejected()
    {
        using var app = await AppAsync();
        var client = await app.LoggedInClientAsync();
        Assert.Equal(HttpStatusCode.NotFound, (await ChooseAsync(client, "x&Recursive=true")).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync("/api/jobs/estimate?itemId=nope&quality=small&languages=de")).StatusCode);
        Assert.Equal(HttpStatusCode.BadRequest, (await client.PostAsJsonAsync("/api/stick/removed", new { })).StatusCode);
        Assert.DoesNotContain(app.Jellyfin.Requests, r => r.PathAndQuery.Contains("Recursive=true&Fields"));
    }

    [Fact]
    public async Task FileToBeMadeAgainUsesTheItemAsJellyfinHasItNow()
    {
        using var app = await AppAsync(cacheGigabytes: 0.000_001);
        var client = await app.LoggedInClientAsync();
        await ChooseAsync(client, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        await client.PostAsync($"/api/jobs/{(await JobsAsync(client)).Single()!["id"]}/downloaded", null);
        await ChooseAsync(client, FakeJellyfin.SecondMovieId); // evicts the first file
        await app.Queue.WaitUntilIdleAsync(Wait);
        await client.PostAsJsonAsync("/api/stick/removed", new { itemIds = new[] { FakeJellyfin.MovieId } });

        // Meanwhile the file was replaced in Jellyfin (here: a path that does not exist).
        app.Jellyfin.BrokenItemId = FakeJellyfin.MovieId;
        await ChooseAsync(client, FakeJellyfin.MovieId);
        await app.Queue.WaitUntilIdleAsync(Wait);
        using var scope = app.Services.CreateScope();
        var variant = scope.ServiceProvider.GetRequiredService<MovieStickDb>().Variants.Single(v => v.ItemId == FakeJellyfin.MovieId);
        Assert.Equal("/nonexistent/movie.mkv", variant.SourcePath);
        Assert.Equal(VariantState.Failed, variant.State);
    }

    [Fact]
    public async Task LogoutDropsFilesNobodyWaitsFor()
    {
        using var app = await AppAsync();
        var client = await app.LoggedInClientAsync();
        await ChooseAsync(client, FakeJellyfin.Season1Id);
        await client.PostAsync("/api/auth/logout", null);
        await app.Queue.WaitUntilIdleAsync(Wait);
        using var scope = app.Services.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<MovieStickDb>();
        Assert.Empty(db.Jobs);
        Assert.DoesNotContain(db.Variants, v => v.State != VariantState.Ready);
    }

    [Fact]
    public void QueueTakesTurnsBetweenDevices()
    {
        var waiting = new List<(string, string, long)>
        {
            ("tablet", "t1", 1), ("tablet", "t2", 2), ("tablet", "t3", 3), ("phone", "p1", 4),
        };
        var served = new Dictionary<string, DateTimeOffset>();
        var order = new List<string>();
        for (var minute = 0; waiting.Count > 0; minute++)
        {
            var next = TranscodeQueue.ChooseNext(waiting, served)!.Value;
            order.Add(next.VariantId);
            served[next.DeviceId] = DateTimeOffset.UnixEpoch.AddMinutes(minute);
            waiting.RemoveAll(w => w.Item2 == next.VariantId);
        }
        Assert.Equal(["t1", "p1", "t2", "t3"], order);
    }
}
