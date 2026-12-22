namespace MovieStick.Server.Data;

/// <summary>The newest progress time an app installation has sent for a title of a Jellyfin account (spec 3.5), as
/// the device stated it. An entry is news only if it is newer: an old state the app sends again (also after a new
/// login: the installation keeps its id) cannot undo what happened in Jellyfin since, e.g. "mark as unwatched", which
/// clears Jellyfin's own date. Per installation, so one device with a wrong clock cannot hold back the others.</summary>
public sealed class SyncedProgress
{
    public required string JellyfinUserId { get; set; }
    public required string DeviceId { get; set; }
    public required string ItemId { get; set; }
    public DateTimeOffset UpdatedAt { get; set; }
}
