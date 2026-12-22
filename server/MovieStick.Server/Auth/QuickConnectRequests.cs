using System.Collections.Concurrent;
using Microsoft.Extensions.Options;
using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Auth;

/// <summary>Quick Connect requests waiting for their confirmation in Jellyfin. Only in memory: a restart lets the
/// app start over with a new code. Jellyfin's secret never leaves the server.</summary>
internal sealed class QuickConnectRequests(TimeProvider time, IOptions<MovieStickOptions> options)
{
    private readonly ConcurrentDictionary<string, Pending> pending = new();

    public sealed record Pending(JellyfinDevice Device, string Secret, DateTimeOffset StartedAt);

    public string Add(JellyfinDevice device, string secret)
    {
        RemoveExpired();
        var id = Guid.NewGuid().ToString("N");
        pending[id] = new Pending(device, secret, time.GetUtcNow());
        return id;
    }

    public Pending? Get(string id)
    {
        RemoveExpired();
        return pending.GetValueOrDefault(id);
    }

    public void Remove(string id) => pending.TryRemove(id, out _);

    /// <summary>Claims a request for its login: of polls that overlap, only one gets it.</summary>
    public Pending? Take(string id) => pending.TryRemove(id, out var request) ? request : null;

    /// <summary>Puts a claimed request back when its login failed for a passing reason.</summary>
    public void Restore(string id, Pending request) => pending.TryAdd(id, request);

    private void RemoveExpired()
    {
        var limit = time.GetUtcNow() - options.Value.Auth.QuickConnectTimeout;
        foreach (var (id, request) in pending)
            if (request.StartedAt < limit) pending.TryRemove(id, out _);
    }
}
