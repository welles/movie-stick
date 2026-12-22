using System.Diagnostics;

namespace MovieStick.Server.Tests;

/// <summary>Small generated video files for tests that run the real ffmpeg (software encoding).</summary>
public static class TestMedia
{
    private static readonly SemaphoreSlim Lock = new(1, 1);
    private static string? movie;

    /// <summary>A 4 s movie larger than 1080p (2048×1152, H.264) with German 5.1, German audio description and an
    /// English default track, and German, German forced and English SRT subtitles. Made once per test run.</summary>
    public static async Task<string> MovieAsync()
    {
        await Lock.WaitAsync();
        try
        {
            if (movie is not null && File.Exists(movie)) return movie;
            var directory = Path.Combine(Path.GetTempPath(), "movie-stick-tests", "media");
            Directory.CreateDirectory(directory);
            var path = Path.Combine(directory, $"movie-{Guid.NewGuid():N}.mkv");
            var srt = Path.Combine(directory, "sub.srt");
            await File.WriteAllTextAsync(srt, "1\n00:00:00,500 --> 00:00:02,000\nHallo\n\n2\n00:00:02,500 --> 00:00:03,500\nWelt\n");

            await RunAsync("ffmpeg", [
                "-hide_banner", "-loglevel", "error", "-y",
                "-f", "lavfi", "-i", "testsrc2=size=2048x1152:rate=24:duration=4",
                "-f", "lavfi", "-i", "sine=frequency=440:duration=4",
                "-f", "lavfi", "-i", "sine=frequency=660:duration=4",
                "-f", "lavfi", "-i", "sine=frequency=880:duration=4",
                "-i", srt, "-i", srt, "-i", srt,
                "-map", "0:v", "-map", "1:a", "-map", "2:a", "-map", "3:a", "-map", "4:s", "-map", "5:s", "-map", "6:s",
                "-c:v", "libx264", "-preset", "ultrafast",
                "-c:a", "aac", "-filter:a:0", "aformat=channel_layouts=5.1", "-ac:a:1", "2", "-ac:a:2", "2",
                "-c:s", "srt",
                "-metadata:s:a:0", "language=ger", "-metadata:s:a:0", "title=Deutsch 5.1",
                "-metadata:s:a:1", "language=ger", "-metadata:s:a:1", "title=Deutsch [Audio Description]",
                "-metadata:s:a:2", "language=eng", "-metadata:s:a:2", "title=English",
                "-disposition:a:0", "0", "-disposition:a:1", "0", "-disposition:a:2", "default",
                "-metadata:s:s:0", "language=ger", "-metadata:s:s:1", "language=ger", "-metadata:s:s:1", "title=Forced",
                "-metadata:s:s:2", "language=eng",
                "-disposition:s:1", "forced",
                path]);
            movie = path;
            return path;
        }
        finally
        {
            Lock.Release();
        }
    }

    public static async Task RunAsync(string tool, IEnumerable<string> args)
    {
        var start = new ProcessStartInfo(tool) { RedirectStandardError = true, UseShellExecute = false };
        foreach (var arg in args) start.ArgumentList.Add(arg);
        using var process = Process.Start(start)!;
        var error = await process.StandardError.ReadToEndAsync();
        await process.WaitForExitAsync();
        if (process.ExitCode != 0) throw new InvalidOperationException($"{tool} failed: {error}");
    }
}
