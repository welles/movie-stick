using Microsoft.Extensions.Options;
using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Library;

/// <summary>Posters and backdrops from Jellyfin, scaled. Kept on disk under the cache directory only when the
/// request names the image's current tag in Jellyfin: such a file never changes (a new image gets a new tag), and
/// made-up tags cannot fill the cache. Requests without a tag or with an outdated one are answered from Jellyfin
/// without storing anything.</summary>
internal sealed class ImageCache(JellyfinClient jellyfin, IOptions<MovieStickOptions> options)
{
    public static readonly string[] Types = ["Primary", "Backdrop", "Thumb"];

    /// <summary>Either a cached file or the bytes of an image that was not stored.</summary>
    public sealed record Image(string? File, byte[]? Bytes, bool Cacheable);

    private string Directory => Path.Combine(options.Value.Cache.Path, "images");

    public async Task<Image?> GetAsync(JellyfinDevice device, string userId, string itemId, string type, int maxWidth, string? tag, CancellationToken ct)
    {
        if (tag is not null)
        {
            var file = Path.Combine(Directory, $"{itemId}-{type}-{maxWidth}-{tag}.jpg");
            if (File.Exists(file)) return new Image(file, null, Cacheable: true);

            if (await IsCurrentTagAsync(device, userId, itemId, type, tag, ct))
            {
                var bytes = await jellyfin.GetImageAsync(device, itemId, type, maxWidth, tag, ct);
                if (bytes is null) return null;
                System.IO.Directory.CreateDirectory(Directory);
                var temporary = file + "." + Guid.NewGuid().ToString("N") + ".tmp";
                await File.WriteAllBytesAsync(temporary, bytes, ct);
                File.Move(temporary, file, overwrite: true);
                return new Image(file, null, Cacheable: true);
            }
        }

        var current = await jellyfin.GetImageAsync(device, itemId, type, maxWidth, tag: null, ct);
        return current is null ? null : new Image(null, current, Cacheable: false);
    }

    private async Task<bool> IsCurrentTagAsync(JellyfinDevice device, string userId, string itemId, string type, string tag, CancellationToken ct)
    {
        var item = await jellyfin.GetItemAsync(device, userId, itemId, ct);
        var current = type == "Backdrop" ? item?.BackdropImageTags?.FirstOrDefault() : item?.ImageTags?.GetValueOrDefault(type);
        return current == tag;
    }
}
