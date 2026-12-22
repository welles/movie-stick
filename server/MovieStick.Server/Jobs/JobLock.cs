namespace MovieStick.Server.Jobs;

/// <summary>Changes to jobs and files are check-then-change (skip what a device has, reuse a shared file, drop a file
/// nobody waits for, evict from the cache): they run one at a time, so a double tap, two devices choosing the same
/// film, a cancel or logout while another device chooses that film, or an eviction while it is chosen again cannot
/// collide. Not re-entrant: take it once, at the outermost caller.</summary>
public static class JobLock
{
    public static readonly SemaphoreSlim Semaphore = new(1, 1);

    public static async Task<T> RunAsync<T>(Func<Task<T>> action, CancellationToken ct = default)
    {
        await Semaphore.WaitAsync(ct);
        try
        {
            return await action();
        }
        finally
        {
            Semaphore.Release();
        }
    }

    public static Task RunAsync(Func<Task> action, CancellationToken ct = default) =>
        RunAsync(async () => { await action(); return true; }, ct);
}
