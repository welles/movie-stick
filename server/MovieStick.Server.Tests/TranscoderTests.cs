using Microsoft.Extensions.Logging.Abstractions;
using Microsoft.Extensions.Options;
using MovieStick.Server.Media;

namespace MovieStick.Server.Tests;

/// <summary>Runs the real ffmpeg in software (libx265); needs ffmpeg and ffprobe on the PATH.</summary>
public class TranscoderTests
{
    private static IOptions<MovieStickOptions> Options() =>
        Microsoft.Extensions.Options.Options.Create(new MovieStickOptions { Transcode = { HardwareAcceleration = "none" } });

    [Fact]
    public async Task MakesASmallHevcFileWithTheChosenTracks()
    {
        var source = await TestMedia.MovieAsync();
        var output = Path.Combine(Path.GetTempPath(), "movie-stick-tests", $"out-{Guid.NewGuid():N}.mkv");
        var probe = new MediaProbe(Options());
        var transcoder = new Transcoder(probe, Options(), NullLogger<Transcoder>.Instance);
        var reports = new List<double>();

        try
        {
            var result = await transcoder.TranscodeAsync(
                new TranscodeRequest(source, output, QualityProfiles.Medium, LanguageMode.GermanElseOriginal, "en", "Testfilm"),
                new SynchronousProgress(reports.Add), CancellationToken.None);

            Assert.True(File.Exists(output));
            Assert.False(File.Exists(output + ".part"));
            Assert.Equal(new FileInfo(output).Length, result.SizeBytes);
            Assert.Equal(64, result.Sha256.Length);
            Assert.False(result.CopiedVideo);
            Assert.Equal(1, reports[^1]);

            var info = await probe.ProbeAsync(output, CancellationToken.None);
            var video = info.MainVideo!;
            Assert.Equal("hevc", video.Codec);
            Assert.Equal((1920, 1080), (video.Width, video.Height));
            Assert.True(video.Default);

            var audio = info.Streams.Where(s => s.Type == "audio").ToList();
            Assert.Equal(["Deutsch", "Deutsch – Audiodeskription"], audio.Select(a => a.Title));
            Assert.All(audio, a => Assert.Equal(("aac", 2), (a.Codec, a.Channels)));
            Assert.All(audio, a => Assert.Equal("ger", a.Language));
            Assert.Equal([true, false], audio.Select(a => a.Default));

            var subtitles = info.Streams.Where(s => s.Type == "subtitle").ToList();
            Assert.Equal(["Deutsch", "Deutsch (nur Fremdsprachiges)"], subtitles.Select(s => s.Title));
            Assert.Equal([false, true], subtitles.Select(s => s.Forced));
            Assert.All(subtitles, s => Assert.Equal("subrip", s.Codec));
        }
        finally
        {
            File.Delete(output);
        }
    }

    [Fact]
    public async Task CancellingStopsFfmpegAndLeavesNoFile()
    {
        var source = await TestMedia.MovieAsync();
        var output = Path.Combine(Path.GetTempPath(), "movie-stick-tests", $"out-{Guid.NewGuid():N}.mkv");
        var transcoder = new Transcoder(new MediaProbe(Options()), Options(), NullLogger<Transcoder>.Instance);
        using var cts = new CancellationTokenSource();
        var progress = new SynchronousProgress(_ => cts.Cancel());

        await Assert.ThrowsAnyAsync<OperationCanceledException>(() => transcoder.TranscodeAsync(
            new TranscodeRequest(source, output, QualityProfiles.Small, LanguageMode.GermanAndOriginal, "en", "Testfilm"), progress, cts.Token));
        Assert.False(File.Exists(output));
        Assert.False(File.Exists(output + ".part"));
    }

    private sealed class SynchronousProgress(Action<double> report) : IProgress<double>
    {
        public void Report(double value) => report(value);
    }
}
