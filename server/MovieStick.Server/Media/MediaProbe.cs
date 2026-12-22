using System.Diagnostics;
using System.Text.Json;
using Microsoft.Extensions.Options;

namespace MovieStick.Server.Media;

/// <summary>Reads streams and duration of a file with ffprobe.</summary>
public sealed class MediaProbe(IOptions<MovieStickOptions> options)
{
    public async Task<MediaInfo> ProbeAsync(string path, CancellationToken ct)
    {
        var start = new ProcessStartInfo(options.Value.Transcode.FfprobePath)
        {
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
        };
        foreach (var arg in new[] { "-v", "error", "-print_format", "json", "-show_format", "-show_streams", path })
            start.ArgumentList.Add(arg);

        using var process = Process.Start(start) ?? throw new MediaException("ffprobe could not be started.", MediaException.Unreadable);
        var output = process.StandardOutput.ReadToEndAsync(CancellationToken.None);
        var error = process.StandardError.ReadToEndAsync(CancellationToken.None);
        try
        {
            await process.WaitForExitAsync(ct);
        }
        catch (OperationCanceledException)
        {
            try { process.Kill(entireProcessTree: true); } catch (InvalidOperationException) { }
            throw;
        }
        if (process.ExitCode != 0)
            throw new MediaException($"ffprobe failed for {path}: {(await error).Trim()}", MediaException.Unreadable);

        var parsed = JsonSerializer.Deserialize<FfprobeOutput>(await output) ?? throw new MediaException("ffprobe gave no output.", MediaException.Unreadable);
        return parsed.ToMediaInfo();
    }
}

/// <summary>A file could not be read or transcoded. The message (details, paths) goes to the log; the reason is a
/// short German text the app shows.</summary>
public sealed class MediaException(string message, string reason = MediaException.Failed) : Exception(message)
{
    public const string Failed = "Das Umwandeln ist fehlgeschlagen.";
    public const string Unreadable = "Die Quelldatei ist nicht lesbar.";
    public const string BadResult = "Das Ergebnis war fehlerhaft.";

    public string Reason { get; } = reason;
}
