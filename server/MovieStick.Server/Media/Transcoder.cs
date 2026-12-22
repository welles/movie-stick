using System.Diagnostics;
using System.Globalization;
using System.Security.Cryptography;
using Microsoft.Extensions.Options;

namespace MovieStick.Server.Media;

public sealed record TranscodeRequest(string Source, string Output, QualityProfile Profile, LanguageMode Languages, string? OriginalLanguage, string Title);

public sealed record TranscodeResult(long SizeBytes, string Sha256, double DurationSeconds, TrackSelection Tracks, bool CopiedVideo, bool Capped);

/// <summary>Runs ffmpeg for one file (spec 4.2): quality-based first; if the video came out above the level's cap,
/// once more at a fixed rate below it. Checks the result and hashes it.</summary>
public sealed class Transcoder(MediaProbe probe, IOptions<MovieStickOptions> options, ILogger<Transcoder> logger)
{
    public async Task<TranscodeResult> TranscodeAsync(TranscodeRequest request, IProgress<double>? progress, CancellationToken ct)
    {
        var settings = options.Value.Transcode;
        var hardware = settings.HardwareAcceleration.Equals("qsv", StringComparison.OrdinalIgnoreCase);
        var source = await probe.ProbeAsync(request.Source, ct);
        if (source.DurationSeconds <= 0) throw new MediaException($"{request.Source} has no duration.", MediaException.Unreadable);
        var tracks = TrackSelection.Select(source, request.Languages, request.OriginalLanguage);
        if (tracks.Audio.Count == 0) throw new MediaException($"{request.Source} has no audio track.", "Die Quelldatei hat keine Tonspur.");

        Directory.CreateDirectory(Path.GetDirectoryName(request.Output)!);
        var temporary = request.Output + ".part";
        try
        {
            var plan = TranscodePlan.Build(source, tracks, request.Profile, request.Source, temporary, request.Title, hardware, settings.QsvDevice);
            await RunAsync(plan, source.DurationSeconds, progress, weight: (0, plan.CopiesVideo ? 1 : 0.85), ct);
            var output = await probe.ProbeAsync(temporary, ct);
            Verify(source, output, tracks);

            var capped = false;
            var videoKbps = VideoKbps(output, tracks, request.Profile);
            if (!plan.CopiesVideo && videoKbps > request.Profile.CapVideoKbps)
            {
                logger.LogInformation("{Title}: video at {Kbps} kbit/s is above the cap of {Cap}; encoding again at a fixed rate",
                    request.Title, (int)videoKbps, request.Profile.CapVideoKbps);
                plan = TranscodePlan.Build(source, tracks, request.Profile, request.Source, temporary, request.Title, hardware, settings.QsvDevice,
                    capKbps: request.Profile.CapVideoKbps);
                await RunAsync(plan, source.DurationSeconds, progress, weight: (0.85, 0.15), ct);
                output = await probe.ProbeAsync(temporary, ct);
                Verify(source, output, tracks);
                capped = true;
            }

            var sha256 = await HashAsync(temporary, ct);
            File.Move(temporary, request.Output, overwrite: true);
            progress?.Report(1);
            return new TranscodeResult(new FileInfo(request.Output).Length, sha256, output.DurationSeconds, tracks, plan.CopiesVideo, capped);
        }
        finally
        {
            if (File.Exists(temporary)) File.Delete(temporary);
        }
    }

    private async Task RunAsync(TranscodePlan plan, double duration, IProgress<double>? progress, (double Start, double Share) weight, CancellationToken ct)
    {
        var start = new ProcessStartInfo(options.Value.Transcode.FfmpegPath)
        {
            RedirectStandardOutput = true,
            RedirectStandardError = true,
            UseShellExecute = false,
        };
        foreach (var arg in plan.Arguments) start.ArgumentList.Add(arg);

        using var process = Process.Start(start) ?? throw new MediaException("ffmpeg could not be started.");
        // The GPU and disks are shared with Jellyfin: stay behind it.
        try { process.PriorityClass = ProcessPriorityClass.BelowNormal; } catch (Exception e) when (e is InvalidOperationException or System.ComponentModel.Win32Exception) { }

        var errors = process.StandardError.ReadToEndAsync(CancellationToken.None);
        try
        {
            while (await process.StandardOutput.ReadLineAsync(ct) is { } line)
            {
                // -progress: key=value lines; out_time_us is the position in the output.
                if (line.StartsWith("out_time_us=", StringComparison.Ordinal)
                    && long.TryParse(line["out_time_us=".Length..], CultureInfo.InvariantCulture, out var micros) && micros > 0)
                    progress?.Report(weight.Start + weight.Share * Math.Clamp(micros / 1_000_000.0 / duration, 0, 1));
            }
            await process.WaitForExitAsync(ct);
        }
        catch (OperationCanceledException)
        {
            try { process.Kill(entireProcessTree: true); } catch (InvalidOperationException) { }
            throw;
        }

        if (process.ExitCode != 0)
        {
            var message = (await errors).Trim();
            if (message.Length > 2000) message = message[^2000..];
            throw new MediaException($"ffmpeg failed ({process.ExitCode}): {message}");
        }
    }

    /// <summary>Video as long as the source's (±2 s) and all chosen tracks present. Without a length of its own,
    /// the source's video is only known up to the longest track; then the result may be up to 5 % shorter.</summary>
    private static void Verify(MediaInfo source, MediaInfo output, TrackSelection tracks)
    {
        var expected = source.VideoDurationSeconds;
        var actual = output.VideoDurationSeconds;
        var fits = source.MainVideo?.DurationSeconds is not null
            ? Math.Abs(actual - expected) <= 2
            : actual <= expected + 2 && actual >= expected - Math.Max(2, expected * 0.05);
        if (!fits)
            throw new MediaException($"Result is {actual:0.0} s long, the source video {expected:0.0} s.", MediaException.BadResult);
        var trackCount = 1 + tracks.Audio.Count + tracks.Subtitles.Count;
        if (output.Streams.Count != trackCount)
            throw new MediaException($"Result has {output.Streams.Count} tracks instead of {trackCount}.", MediaException.BadResult);
        if (output.MainVideo?.Codec != "hevc")
            throw new MediaException("Result has no HEVC video.", MediaException.BadResult);
    }

    /// <summary>Video rate of the result: everything minus the audio tracks at their nominal rate.</summary>
    private static double VideoKbps(MediaInfo output, TrackSelection tracks, QualityProfile profile) =>
        output.AverageBitRate / 1000 - tracks.Audio.Count * profile.AudioKbps;

    private static async Task<string> HashAsync(string path, CancellationToken ct)
    {
        await using var stream = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read, 1 << 20, useAsync: true);
        return Convert.ToHexStringLower(await SHA256.HashDataAsync(stream, ct));
    }
}
