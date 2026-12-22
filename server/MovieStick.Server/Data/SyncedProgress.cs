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
    /// <summary>The mark: the newest time sent, but at most the time it arrived (a clock that ran ahead and was
    /// corrected since must not shadow real progress after it).</summary>
    public DateTimeOffset UpdatedAt { get; set; }

    /// <summary>The app's own last time exactly as the device sent it, to recognise the same state sent again.</summary>
    public DateTimeOffset SentAt { get; set; }

    /// <summary>Jellyfin's time of the last state the app was given to take over; sent back, it is no news either.</summary>
    public DateTimeOffset? AdoptedAt { get; set; }
}
