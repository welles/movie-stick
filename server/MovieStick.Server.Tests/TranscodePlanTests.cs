using MovieStick.Server.Media;

namespace MovieStick.Server.Tests;

public class TranscodePlanTests
{
    private static MediaInfo Media(string codec, int width, int height, long sizeBytes, double seconds = 7200, string pixelFormat = "yuv420p", string? transfer = "bt709", string? fieldOrder = "progressive") =>
        new(seconds, sizeBytes, [
            new MediaStream(0, "video", codec, null, null, true, false, false, false, width, height, pixelFormat, transfer, FieldOrder: fieldOrder),
            new MediaStream(1, "audio", "ac3", "ger", null, true, false, false, false, Channels: 6),
        ]);

    private static TranscodePlan Plan(MediaInfo media, bool hardware = true, int? cap = null) =>
        TranscodePlan.Build(media, TrackSelection.Select(media, LanguageMode.GermanElseOriginal, null), QualityProfiles.Medium,
            "/media/in.mkv", "/cache/out.mkv", "Film", hardware, "/dev/dri/renderD128", cap);

    [Fact]
    public void HugeRemuxIsAlwaysEncoded()
    {
        // 1080p HEVC with 30 GB over 2 h (≈ 33 Mbit/s).
        var plan = Plan(Media("hevc", 1920, 1080, 30_000_000_000));
        Assert.False(plan.CopiesVideo);
        Assert.Contains("hevc_qsv", plan.Arguments);
        Assert.Contains("-global_quality", plan.Arguments);
        Assert.DoesNotContain("-maxrate", plan.Arguments);
    }

    [Fact]
    public void SmallHevcIsCopied()
    {
        // 1080p HEVC with 800 MB over 2 h (≈ 0.9 Mbit/s, below the expected 1 Mbit/s of "Mittel").
        var plan = Plan(Media("hevc", 1920, 800, 800_000_000));
        Assert.True(plan.CopiesVideo);
        Assert.Equal("copy", plan.Arguments[plan.Arguments.ToList().IndexOf("-c:v") + 1]);
        Assert.DoesNotContain("-init_hw_device", plan.Arguments);
    }

    [Theory]
    [InlineData("h264", 1920, 800, 800_000_000, "yuv420p")] // not HEVC
    [InlineData("hevc", 3840, 2160, 800_000_000, "yuv420p")] // larger than 1080p
    [InlineData("hevc", 1920, 1080, 800_000_000, "yuv420p10le")] // 10 bit
    [InlineData("hevc", 1920, 1080, 800_000_000, "yuv444p")] // 4:4:4
    public void OnlySmallHevcIsCopied(string codec, int width, int height, long size, string pixelFormat) =>
        Assert.False(Plan(Media(codec, width, height, size, pixelFormat: pixelFormat)).CopiesVideo);

    [Fact]
    public void CappedPassUsesAFixedRate()
    {
        var plan = Plan(Media("h264", 1920, 1080, 10_000_000_000), cap: 2000);
        Assert.Contains("-maxrate", plan.Arguments);
        Assert.Contains("2000k", plan.Arguments);
        Assert.Contains("1800k", plan.Arguments);
        Assert.DoesNotContain("-global_quality", plan.Arguments);
    }

    [Fact]
    public void HdrIsToneMapped()
    {
        var plan = Plan(Media("hevc", 3840, 2160, 50_000_000_000, pixelFormat: "yuv420p10le", transfer: "smpte2084"));
        Assert.Contains(plan.Arguments, a => a.StartsWith("vpp_qsv=tonemap=1:w=1920:h=1080", StringComparison.Ordinal));
    }

    [Fact]
    public void UnusualCodecIsDecodedInSoftwareAndUploaded()
    {
        var plan = Plan(Media("mpeg4", 720, 400, 1_500_000_000));
        Assert.DoesNotContain("-hwaccel", plan.Arguments);
        Assert.Contains(plan.Arguments, a => a.Contains("hwupload", StringComparison.Ordinal));
    }

    [Fact]
    public void SurroundIsFoldedDownWithTheCentre()
    {
        var plan = Plan(Media("h264", 1920, 1080, 10_000_000_000));
        Assert.Contains(plan.Arguments, a => a.StartsWith("pan=stereo|c0=0.45*c2", StringComparison.Ordinal));
    }

    [Theory]
    [InlineData("h264", "yuv420p10le", false)] // 10-bit H.264: the iGPU cannot decode it
    [InlineData("h264", "yuv444p", false)]
    [InlineData("hevc", "yuv420p10le", true)]
    [InlineData("av1", "yuv420p", true)]
    public void DecodesOnTheGpuOnlyWhatItCan(string codec, string pixelFormat, bool gpu)
    {
        var plan = Plan(Media(codec, 1920, 1080, 10_000_000_000, pixelFormat: pixelFormat));
        Assert.Equal(gpu, plan.Arguments.Contains("-hwaccel"));
        Assert.Equal(!gpu, plan.Arguments.Any(a => a.Contains("hwupload", StringComparison.Ordinal)));
    }

    [Fact]
    public void QuickSyncUsesTheConfiguredRenderNode()
    {
        var args = Plan(Media("h264", 1920, 1080, 10_000_000_000)).Arguments.ToList();
        Assert.Equal("vaapi=va:/dev/dri/renderD128", args[args.IndexOf("-init_hw_device") + 1]);
        Assert.Contains("qsv=hw@va", args);
    }

    [Fact]
    public void InterlacedVideoIsDeinterlaced()
    {
        var dvd = Media("mpeg2video", 720, 576, 4_000_000_000, fieldOrder: "tt");
        Assert.Contains(Plan(dvd).Arguments, a => a.StartsWith("vpp_qsv=deinterlace=2:w=720:h=576", StringComparison.Ordinal));
        Assert.Contains(Plan(dvd, hardware: false).Arguments, a => a.StartsWith("bwdif=mode=send_frame,scale=", StringComparison.Ordinal));
        Assert.Contains(Plan(Media("h264", 1920, 1080, 10_000_000_000)).Arguments, a => a.StartsWith("scale_qsv=", StringComparison.Ordinal));
        Assert.False(Plan(Media("hevc", 1920, 1080, 800_000_000, fieldOrder: "bb")).CopiesVideo);
    }

    [Fact]
    public void DownmixCannotClip()
    {
        foreach (var channels in new[] { 6, 8 })
        {
            var filter = TranscodePlan.DownmixFilter(channels)!;
            var left = filter.Split('|')[1][3..];
            var sum = left.Split('+').Sum(term => double.Parse(term.Split('*')[0], System.Globalization.CultureInfo.InvariantCulture));
            Assert.InRange(sum, 0.95, 1.0);
        }
    }

    [Fact]
    public void VideoDurationComesFromTheMatroskaTag()
    {
        var json = """{"streams":[{"index":0,"codec_type":"video","codec_name":"h264","tags":{"DURATION":"01:02:03.500000000"}},{"index":1,"codec_type":"audio","codec_name":"aac"},{"index":2,"codec_type":"video","codec_name":"hevc","tags":{"DURATION-eng":"00:10:00.000000000"}}],"format":{"duration":"3800.0","size":"100"}}""";
        var media = System.Text.Json.JsonSerializer.Deserialize<FfprobeOutput>(json)!.ToMediaInfo();
        Assert.Equal(3723.5, media.VideoDurationSeconds, 3);
        Assert.Equal(3800, media.DurationSeconds);
        Assert.Equal(600, media.Streams[2].DurationSeconds);
    }

    [Theory]
    [InlineData(3840, 2160, 1920, 1080)]
    [InlineData(1920, 800, 1920, 800)]
    [InlineData(1280, 720, 1280, 720)]
    [InlineData(4096, 1716, 1920, 804)]
    [InlineData(1440, 1080, 1440, 1080)]
    [InlineData(2048, 1152, 1920, 1080)]
    public void FitsInto1080p(int width, int height, int expectedWidth, int expectedHeight) =>
        Assert.Equal((expectedWidth, expectedHeight), TranscodePlan.FitInto(width, height));
}
