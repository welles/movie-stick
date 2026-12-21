using System.Net;
using System.Net.Http.Json;
using System.Text.Json.Nodes;

namespace MovieStick.Server.Tests;

public class LibraryTests
{
    [Fact]
    public async Task MoviesAreListedWithTheDevicesToken()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();

        var page = await client.GetFromJsonAsync<JsonObject>("/api/library/movies?sort=added&search=boot");
        var items = page!["items"]!.AsArray();
        Assert.Single(items);
        var movie = items[0]!;
        Assert.Equal(FakeJellyfin.MovieId, movie["id"]!.GetValue<string>());
        Assert.Equal("movie", movie["type"]!.GetValue<string>());
        Assert.Equal(1981, movie["year"]!.GetValue<int>());
        Assert.Equal(8964, movie["runtimeSeconds"]!.GetValue<long>());
        Assert.Equal(60, movie["playbackPositionSeconds"]!.GetValue<long>());

        var request = app.Jellyfin.Requests.Last(r => r.PathAndQuery.StartsWith("/Items?"));
        Assert.Contains("IncludeItemTypes=Movie", request.PathAndQuery);
        Assert.Contains("SortBy=DateCreated,SortName", request.PathAndQuery);
        Assert.Contains("SortOrder=Descending", request.PathAndQuery);
        Assert.Contains("SearchTerm=boot", request.PathAndQuery);
        Assert.Contains($"userId={FakeJellyfin.UserId}", request.PathAndQuery);
        Assert.Contains("Token=\"jf-token-1\"", request.Authorization);
    }

    [Fact]
    public async Task ShowsAndCollectionsAreListed()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();

        var shows = await client.GetFromJsonAsync<JsonObject>("/api/library/shows");
        Assert.Equal("series", shows!["items"]![0]!["type"]!.GetValue<string>());
        Assert.Equal(3, shows["items"]![0]!["childCount"]!.GetValue<int>());

        var collections = await client.GetFromJsonAsync<JsonObject>("/api/library/collections");
        Assert.Equal("collection", collections!["items"]![0]!["type"]!.GetValue<string>());
        Assert.Equal(2, collections["items"]![0]!["childCount"]!.GetValue<int>());
    }

    [Fact]
    public async Task ItemDetails()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();

        var details = await client.GetFromJsonAsync<JsonObject>($"/api/library/items/{FakeJellyfin.MovieId}");
        Assert.Equal("U-96 auf Feindfahrt.", details!["overview"]!.GetValue<string>());
        Assert.Equal("de", details["originalLanguage"]!.GetValue<string>());
        Assert.Equal("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", details["backdropTag"]!.GetValue<string>());

        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync("/api/library/items/99999999999999999999999999999999")).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync("/api/library/items/not-an-id")).StatusCode);
    }

    [Fact]
    public async Task SeasonsCountTheirEpisodes()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();

        var seasons = await client.GetFromJsonAsync<JsonArray>($"/api/library/shows/{FakeJellyfin.SeriesId}/seasons");
        Assert.Equal(2, seasons!.Count);
        Assert.Equal(1, seasons[0]!["number"]!.GetValue<int>());
        Assert.Equal(2, seasons[0]!["episodeCount"]!.GetValue<int>());
        Assert.Equal(3100, seasons[0]!["runtimeSeconds"]!.GetValue<long>());
        Assert.Equal(1, seasons[1]!["episodeCount"]!.GetValue<int>());

        // A movie is no series.
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync($"/api/library/shows/{FakeJellyfin.MovieId}/seasons")).StatusCode);
    }

    [Fact]
    public async Task CollectionListsItsMoviesInReleaseOrder()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();

        var collection = await client.GetFromJsonAsync<JsonObject>($"/api/library/collections/{FakeJellyfin.CollectionId}");
        Assert.Equal("Boot Filmreihe", collection!["collection"]!["name"]!.GetValue<string>());
        Assert.Equal(2, collection["items"]!.AsArray().Count);
        var request = app.Jellyfin.Requests.Last(r => r.PathAndQuery.Contains("ParentId="));
        Assert.Contains("SortBy=PremiereDate,ProductionYear,SortName", request.PathAndQuery);
    }

    [Fact]
    public async Task ImagesAreCachedPerTag()
    {
        using var app = new TestApp();
        var client = await app.LoggedInClientAsync();
        var url = $"/api/library/items/{FakeJellyfin.MovieId}/image?maxWidth=250&tag=aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";

        var first = await client.GetAsync(url);
        Assert.Equal(HttpStatusCode.OK, first.StatusCode);
        Assert.Equal("image/jpeg", first.Content.Headers.ContentType!.MediaType);
        Assert.Contains("immutable", first.Headers.CacheControl!.ToString());
        await client.GetAsync(url);
        Assert.Equal(1, app.Jellyfin.ImageRequests);
        Assert.Contains(app.Jellyfin.Requests, r => r.PathAndQuery.Contains("maxWidth=300"));

        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync($"/api/library/items/{FakeJellyfin.SeriesId}/image")).StatusCode);
        Assert.Equal(HttpStatusCode.NotFound, (await client.GetAsync($"/api/library/items/{FakeJellyfin.MovieId}/image?type=Logo")).StatusCode);
    }
}
