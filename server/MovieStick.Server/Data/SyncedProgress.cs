namespace MovieStick.Server.Data;

/// <summary>The newest progress time a device has sent for a title (spec 3.5). An entry is news only if it is newer:
/// an old state the app sends again cannot undo what happened in Jellyfin since (e.g. "mark as unwatched", which
/// clears Jellyfin's own date).</summary>
public sealed class SyncedProgress
{
    public required string DeviceId { get; set; }
    public Device? Device { get; set; }
    public required string ItemId { get; set; }
    public DateTimeOffset UpdatedAt { get; set; }
}
