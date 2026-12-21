using Microsoft.Extensions.Options;
using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Library;

/// <summary>Posters and backdrops from Jellyfin, scaled and kept on disk under the cache directory. With an image
/// tag in the key, a changed image in Jellyfin gets a new file; old ones are never served for the new tag.</summary>
internal sealed class ImageCache(JellyfinClient jellyfin, IOptions<MovieStickOptions> options)
{
    public static readonly string[] Types = ["Primary", "Backdrop", "Thumb"];

    private string Directory => Path.Combine(options.Value.Cache.Path, "images");

    public async Task<string?> GetAsync(JellyfinDevice device, string itemId, string type, int maxWidth, string? tag, CancellationToken ct)
    {
        var file = Path.Combine(Directory, $"{itemId}-{type}-{maxWidth}-{tag ?? "untagged"}.jpg");
        if (File.Exists(file)) return file;

        var bytes = await jellyfin.GetImageAsync(device, itemId, type, maxWidth, tag, ct);
        if (bytes is null) return null;

        System.IO.Directory.CreateDirectory(Directory);
        var temporary = file + "." + Guid.NewGuid().ToString("N") + ".tmp";
        await File.WriteAllBytesAsync(temporary, bytes, ct);
        File.Move(temporary, file, overwrite: true);
        return file;
    }
}
