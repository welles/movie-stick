using System.Globalization;

namespace MovieStick.Server.Media;

/// <summary>The ffmpeg arguments for one output file (spec 4.2); pure, so it can be tested without ffmpeg.</summary>
public sealed record TranscodePlan(IReadOnlyList<string> Arguments, bool CopiesVideo, int Width, int Height)
{
    public const int MaxWidth = 1920;
    public const int MaxHeight = 1080;

    private static readonly HashSet<string> GpuDecodable = ["h264", "hevc", "av1", "vp9", "mpeg2video", "vc1"];

    /// <param name="capKbps">Second pass for a file whose quality-based result was too large: fixed bit rate.</param>
    public static TranscodePlan Build(
        MediaInfo media, TrackSelection tracks, QualityProfile profile, string source, string output, string title,
        bool hardware, string qsvDevice, int? capKbps = null)
    {
        var video = tracks.Video;
        var (width, height) = FitInto(video.Width ?? MaxWidth, video.Height ?? MaxHeight);
        var copy = capKbps is null && CanCopyVideo(media, video, profile);
        var hdr = video.ColorTransfer is "smpte2084" or "arib-std-b67";

        var args = new List<string> { "-hide_banner", "-nostdin", "-y", "-loglevel", "error", "-nostats", "-progress", "pipe:1" };
        if (hardware && !copy)
        {
            // QSV on top of a VAAPI device on the configured render node (the way Jellyfin does it): with
            // "qsv=hw:<path>" ffmpeg would read the path as an implementation name and pick a node itself.
            args.AddRange(["-init_hw_device", $"vaapi=va:{qsvDevice}", "-init_hw_device", "qsv=hw@va", "-filter_hw_device", "hw"]);
            if (DecodesOnGpu(video)) args.AddRange(["-hwaccel", "qsv", "-hwaccel_output_format", "qsv"]);
        }
        args.AddRange(["-i", source]);

        args.AddRange(["-map", $"0:{video.Index}"]);
        foreach (var track in tracks.Audio) args.AddRange(["-map", $"0:{track.SourceIndex}"]);
        foreach (var track in tracks.Subtitles) args.AddRange(["-map", $"0:{track.SourceIndex}"]);
        // Own metadata only: statistics tags of the source (bit rate, frame counts) would be wrong afterwards.
        args.AddRange(["-map_metadata", "-1", "-map_chapters", "0", "-metadata", $"title={title}", "-disposition:v:0", "default"]);

        // Video
        if (copy)
        {
            args.AddRange(["-c:v", "copy"]);
        }
        else if (hardware)
        {
            var size = $"w={width}:h={height}:format=nv12";
            // Frames decoded in software are uploaded to the GPU first.
            var upload = DecodesOnGpu(video) ? "" : hdr ? "format=p010le,hwupload=extra_hw_frames=64," : "format=nv12,hwupload=extra_hw_frames=64,";
            // vpp_qsv deinterlaces (advanced mode), tone-maps and scales in one pass; plain scaling otherwise.
            var filter = upload + (hdr || video.IsInterlaced
                ? $"vpp_qsv={(video.IsInterlaced ? "deinterlace=2:" : "")}{(hdr ? "tonemap=1:" : "")}{size}"
                : $"scale_qsv={size}");
            args.AddRange(["-vf", filter, "-c:v", "hevc_qsv", "-preset", "slow"]);
            args.AddRange(capKbps is { } cap
                ? ["-b:v", $"{cap * 9 / 10}k", "-maxrate", $"{cap}k", "-bufsize", $"{cap * 2}k"]
                : ["-global_quality", profile.GlobalQuality.ToString(CultureInfo.InvariantCulture)]);
        }
        else
        {
            // Software (development, CI): libx265, CRF like the quality target.
            args.AddRange(["-vf", $"{(video.IsInterlaced ? "bwdif=mode=send_frame," : "")}scale={width}:{height},format=yuv420p", "-c:v", "libx265", "-preset", "fast", "-x265-params", "log-level=error"]);
            args.AddRange(capKbps is { } cap
                ? ["-b:v", $"{cap * 9 / 10}k", "-maxrate", $"{cap}k", "-bufsize", $"{cap * 2}k"]
                : ["-crf", profile.GlobalQuality.ToString(CultureInfo.InvariantCulture)]);
        }

        // Audio: AAC stereo; surround is folded down with the centre (dialogue) emphasised.
        for (var i = 0; i < tracks.Audio.Count; i++)
        {
            var track = tracks.Audio[i];
            var channels = media.Streams.First(s => s.Index == track.SourceIndex).Channels ?? 2;
            args.AddRange([$"-c:a:{i}", "aac", $"-b:a:{i}", $"{profile.AudioKbps}k"]);
            var downmix = DownmixFilter(channels);
            if (downmix is not null) args.AddRange([$"-filter:a:{i}", downmix]);
            else args.AddRange([$"-ac:a:{i}", "2"]);
            args.AddRange([$"-metadata:s:a:{i}", $"language={track.Language ?? "und"}", $"-metadata:s:a:{i}", $"title={track.Title}"]);
            args.AddRange([$"-disposition:a:{i}", track.Default ? "default" : "0"]);
        }

        // Subtitles: text as SRT, pictures (PGS, VobSub) unchanged.
        for (var i = 0; i < tracks.Subtitles.Count; i++)
        {
            var track = tracks.Subtitles[i];
            var sourceStream = media.Streams.First(s => s.Index == track.SourceIndex);
            args.AddRange([$"-c:s:{i}", sourceStream.IsTextSubtitle ? "srt" : "copy"]);
            args.AddRange([$"-metadata:s:s:{i}", $"language={track.Language ?? "und"}", $"-metadata:s:s:{i}", $"title={track.Title}"]);
            args.AddRange([$"-disposition:s:{i}", track.Forced ? "forced" : "0"]);
        }

        args.AddRange(["-max_muxing_queue_size", "4096", "-f", "matroska", output]);
        return new TranscodePlan(args, copy, width, height);
    }

    /// <summary>Decoded on the iGPU only in formats it can (8-bit 4:2:0; 10-bit 4:2:0 for HEVC, AV1 and VP9). Others,
    /// e.g. 10-bit H.264 or 4:4:4, are decoded in software and uploaded.</summary>
    internal static bool DecodesOnGpu(MediaStream video) => GpuDecodable.Contains(video.Codec) && video.PixelFormat switch
    {
        null or "yuv420p" or "yuvj420p" or "nv12" => true,
        "yuv420p10le" or "p010le" => video.Codec is "hevc" or "av1" or "vp9",
        _ => false,
    };

    /// <summary>Copy only what is already HEVC 8-bit, at most 1080p, and not larger than the level would make it
    /// (average rate of the whole file, so a 30 GB 1080p remux is always encoded).</summary>
    public static bool CanCopyVideo(MediaInfo media, MediaStream video, QualityProfile profile) =>
        video.Codec == "hevc"
        && !video.IsInterlaced
        && video.PixelFormat is null or "yuv420p" or "yuvj420p"
        && !video.IsHdrOrHighBitDepth
        && (video.Width ?? int.MaxValue) <= MaxWidth
        && (video.Height ?? int.MaxValue) <= MaxHeight
        && media.AverageBitRate > 0
        && media.AverageBitRate <= profile.ExpectedVideoKbps * 1000;

    /// <summary>Fits a picture into 1920×1080 keeping its aspect ratio; never larger; even sizes.</summary>
    public static (int Width, int Height) FitInto(int width, int height)
    {
        var scale = Math.Min(1.0, Math.Min((double)MaxWidth / width, (double)MaxHeight / height));
        static int Even(double value) => Math.Max(2, (int)Math.Round(value / 2) * 2);
        return (Even(width * scale), Even(height * scale));
    }

    /// <summary>Stereo from 5.1 or 7.1 by channel position (FL FR FC LFE BL BR [SL SR]), without LFE. The centre
    /// (dialogue) weighs most; the gains of each side add up to 1, so loud scenes cannot clip. Other layouts use
    /// ffmpeg's default downmix.</summary>
    internal static string? DownmixFilter(int channels) => channels switch
    {
        6 => "pan=stereo|c0=0.45*c2+0.32*c0+0.23*c4|c1=0.45*c2+0.32*c1+0.23*c5",
        8 => "pan=stereo|c0=0.42*c2+0.30*c0+0.14*c4+0.14*c6|c1=0.42*c2+0.30*c1+0.14*c5+0.14*c7",
        _ => null,
    };
}
