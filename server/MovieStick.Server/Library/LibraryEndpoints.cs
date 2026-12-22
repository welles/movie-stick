using System.Text.RegularExpressions;
using MovieStick.Server.Auth;
using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Library;

/// <summary>The catalog the device's Jellyfin account sees: movies, series with seasons, collections (spec 3.2).</summary>
internal static partial class LibraryEndpoints
{
    private const int DefaultLimit = 100;
    private const int MaxLimit = 300;

    [GeneratedRegex(@"\A[0-9a-f]{32}\z")]
    private static partial Regex ItemIdPattern();

    public static void MapLibraryEndpoints(this IEndpointRouteBuilder app)
    {
        var library = app.MapGroup("/api/library").RequireAuthorization();

        library.MapGet("/movies", (HttpContext context, JellyfinClient jellyfin, string? search, string? sort, int? start, int? limit, CancellationToken ct) =>
            ListAsync(context, jellyfin, "Movie", search, sort, start, limit, ct));

        library.MapGet("/shows", (HttpContext context, JellyfinClient jellyfin, string? search, string? sort, int? start, int? limit, CancellationToken ct) =>
            ListAsync(context, jellyfin, "Series", search, sort, start, limit, ct));

        library.MapGet("/collections", (HttpContext context, JellyfinClient jellyfin, string? search, string? sort, int? start, int? limit, CancellationToken ct) =>
            ListAsync(context, jellyfin, "BoxSet", search, sort, start, limit, ct));

        library.MapGet("/items/{id}", async (string id, HttpContext context, JellyfinClient jellyfin, CancellationToken ct) =>
        {
            if (!ItemIdPattern().IsMatch(id)) return NotFound();
            var device = context.Device();
            var item = await jellyfin.GetItemAsync(device.Jellyfin, device.UserId, id, ct);
            return item is null ? NotFound() : Results.Ok(ItemDetails.From(item));
        });

        library.MapGet("/shows/{id}/seasons", async (string id, HttpContext context, JellyfinClient jellyfin, CancellationToken ct) =>
        {
            if (!ItemIdPattern().IsMatch(id)) return NotFound();
            var device = context.Device();
            var series = await jellyfin.GetItemAsync(device.Jellyfin, device.UserId, id, ct);
            if (series is not { Type: "Series" }) return NotFound();

            var seasons = await jellyfin.GetSeasonsAsync(device.Jellyfin, device.UserId, id, ct);
            var episodes = await jellyfin.GetEpisodesAsync(device.Jellyfin, device.UserId, id, ct);
            var bySeason = episodes.Items.Where(e => e.SeasonId is not null).ToLookup(e => e.SeasonId!);
            return Results.Ok(seasons.Items
                .Select(season =>
                {
                    var own = bySeason[season.Id].ToList();
                    return new Season(
                        season.Id, season.Name, season.IndexNumber, own.Count,
                        own.Sum(e => LibraryItem.Seconds(e.RunTimeTicks) ?? 0),
                        season.PrimaryImageTag, season.UserData?.Played ?? false);
                })
                .Where(season => season.EpisodeCount > 0)
                .ToList());
        });

        library.MapGet("/collections/{id}", async (string id, HttpContext context, JellyfinClient jellyfin, CancellationToken ct) =>
        {
            if (!ItemIdPattern().IsMatch(id)) return NotFound();
            var device = context.Device();
            var collection = await jellyfin.GetItemAsync(device.Jellyfin, device.UserId, id, ct);
            if (collection is not { Type: "BoxSet" }) return NotFound();

            // In order of release, as the films of a series are meant to be watched.
            var items = await jellyfin.GetItemsAsync(device.Jellyfin, device.UserId,
                new ItemQuery { ParentId = id, SortBy = "PremiereDate,ProductionYear,SortName" }, ct);
            return Results.Ok(new CollectionDetails(ItemDetails.From(collection), items.Items.Select(LibraryItem.From).ToList()));
        });

        library.MapGet("/items/{id}/image", async (string id, HttpContext context, ImageCache images, string? type, int? maxWidth, string? tag, CancellationToken ct) =>
        {
            type ??= "Primary";
            if (!ItemIdPattern().IsMatch(id) || !ImageCache.Types.Contains(type)) return NotFound();
            if (tag is not null && !ItemIdPattern().IsMatch(tag)) return NotFound();
            // Widths in steps of 100 px, so the cache does not fill with nearly identical sizes.
            var width = Math.Min((int)Math.Ceiling(Math.Clamp(maxWidth ?? 400, 1, 1920) / 100.0) * 100, 1920);

            var device = context.Device();
            var image = await images.GetAsync(device.Jellyfin, device.UserId, id, type, width, tag, ct);
            if (image is null) return NotFound();
            context.Response.Headers.CacheControl = image.Cacheable ? "private, max-age=31536000, immutable" : "private, max-age=3600";
            return image.File is not null ? Results.File(image.File, "image/jpeg") : Results.Bytes(image.Bytes!, "image/jpeg");
        });
    }

    private static async Task<IResult> ListAsync(HttpContext context, JellyfinClient jellyfin, string type, string? search, string? sort, int? start, int? limit, CancellationToken ct)
    {
        var device = context.Device();
        var (sortBy, sortOrder) = sort switch
        {
            "added" => ("DateCreated,SortName", "Descending,Ascending"),
            "year" => ("ProductionYear,SortName", "Descending,Ascending"),
            _ => ("SortName", "Ascending"),
        };
        var result = await jellyfin.GetItemsAsync(device.Jellyfin, device.UserId, new ItemQuery
        {
            IncludeItemTypes = type,
            Recursive = true,
            SearchTerm = search,
            SortBy = sortBy,
            SortOrder = sortOrder,
            StartIndex = Math.Max(start ?? 0, 0),
            Limit = Math.Clamp(limit ?? DefaultLimit, 1, MaxLimit),
        }, ct);
        return Results.Ok(new Page<LibraryItem>(result.Items.Select(LibraryItem.From).ToList(), result.TotalRecordCount));
    }

    private static IResult NotFound() => Results.NotFound(new ApiError("not_found", "Nicht gefunden."));
}
