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

        using var process = Process.Start(start) ?? throw new MediaException("ffprobe could not be started.");
        var output = process.StandardOutput.ReadToEndAsync(ct);
        var error = process.StandardError.ReadToEndAsync(ct);
        await process.WaitForExitAsync(ct);
        if (process.ExitCode != 0)
            throw new MediaException($"ffprobe failed for {path}: {(await error).Trim()}");

        var parsed = JsonSerializer.Deserialize<FfprobeOutput>(await output) ?? throw new MediaException("ffprobe gave no output.");
        return parsed.ToMediaInfo();
    }
}

/// <summary>A file could not be read or transcoded.</summary>
public sealed class MediaException(string message) : Exception(message);
