namespace MovieStick.Server.Jellyfin;

/// <summary>Jellyfin rejected the device's token (device deleted in Jellyfin, user disabled, …).</summary>
public sealed class JellyfinUnauthorizedException() : Exception("Jellyfin rejected the access token.");

/// <summary>Jellyfin could not be reached or answered with a server error.</summary>
public sealed class JellyfinUnavailableException(string message, Exception? inner = null) : Exception(message, inner);
