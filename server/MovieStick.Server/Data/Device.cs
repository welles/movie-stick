namespace MovieStick.Server.Data;

/// <summary>An app installation logged in with a Jellyfin account (spec 4.1).</summary>
public sealed class Device
{
    /// <summary>UUID the app generates once; also Jellyfin's DeviceId.</summary>
    public required string Id { get; set; }

    public required string Name { get; set; }

    /// <summary>SHA-256 (hex) of the device token the app sends; the token itself is never stored.</summary>
    public required string TokenHash { get; set; }

    public required string JellyfinUserId { get; set; }
    public required string JellyfinUserName { get; set; }

    /// <summary>Jellyfin's access token of this device's session.</summary>
    public required string JellyfinToken { get; set; }

    public DateTimeOffset CreatedAt { get; set; }
    public DateTimeOffset LastSeenAt { get; set; }
}
