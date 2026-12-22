namespace MovieStick.Server.Data;

/// <summary>The newest progress time the apps of a Jellyfin account have sent for a title (spec 3.5), as the device
/// stated it. An entry is news only if it is newer: an old state an app sends again (also after a new login, or from
/// a second device) cannot undo what happened in Jellyfin since, e.g. "mark as unwatched", which clears Jellyfin's
/// own date.</summary>
public sealed class SyncedProgress
{
    public required string JellyfinUserId { get; set; }
    public required string ItemId { get; set; }
    public DateTimeOffset UpdatedAt { get; set; }
}
