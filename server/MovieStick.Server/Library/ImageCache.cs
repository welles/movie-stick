using Microsoft.Extensions.Options;
using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Library;

/// <summary>Posters and backdrops from Jellyfin, scaled. Every request first asks Jellyfin, with the device's
/// token, for the item: an item the account may not see is not found (also for images already on disk), and a
/// revoked session ends there. The image is kept on disk only when the request names its current tag: such a file
/// never changes (a new image gets a new tag), and made-up tags cannot fill the cache. Requests without a tag or with
/// an outdated one get the current image from Jellyfin without storing it.</summary>
internal sealed class ImageCache(JellyfinClient jellyfin, IOptions<MovieStickOptions> options)
{
    public static readonly string[] Types = ["Primary", "Backdrop", "Thumb"];

    /// <summary>Either a cached file or the bytes of an image that was not stored.</summary>
    public sealed record Image(string? File, byte[]? Bytes, bool Cacheable);

    private string Directory => Path.Combine(options.Value.Cache.Path, "images");

    public async Task<Image?> GetAsync(JellyfinDevice device, string userId, string itemId, string type, int maxWidth, string? tag, CancellationToken ct)
    {
        var item = await jellyfin.GetItemAsync(device, userId, itemId, ct);
        if (item is null) return null;
        var currentTag = type == "Backdrop" ? item.BackdropImageTags?.FirstOrDefault() : item.ImageTags?.GetValueOrDefault(type);
        if (currentTag is null) return null;

        if (tag == currentTag)
        {
            var file = Path.Combine(Directory, $"{itemId}-{type}-{maxWidth}-{tag}.jpg");
            if (File.Exists(file)) return new Image(file, null, Cacheable: true);

            var bytes = await jellyfin.GetImageAsync(device, itemId, type, maxWidth, tag, ct);
            if (bytes is null) return null;
            await StoreAsync(file, bytes);
            return new Image(file, null, Cacheable: true);
        }

        var current = await jellyfin.GetImageAsync(device, itemId, type, maxWidth, tag: null, ct);
        return current is null ? null : new Image(null, current, Cacheable: false);
    }

    /// <summary>Written completely even when the request is aborted meanwhile (a few kilobytes), then moved into
    /// place; a temporary file never stays behind.</summary>
    private async Task StoreAsync(string file, byte[] bytes)
    {
        System.IO.Directory.CreateDirectory(Directory);
        var temporary = file + "." + Guid.NewGuid().ToString("N") + ".tmp";
        try
        {
            await File.WriteAllBytesAsync(temporary, bytes, CancellationToken.None);
            File.Move(temporary, file, overwrite: true);
        }
        finally
        {
            File.Delete(temporary);
        }
    }
}
