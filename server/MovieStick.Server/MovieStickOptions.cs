namespace MovieStick.Server;

/// <summary>Configuration section "MovieStick" (environment: MovieStick__…).</summary>
public sealed class MovieStickOptions
{
    public const string Section = "MovieStick";

    /// <summary>SQLite database and other state that must survive (/data in the image).</summary>
    public string DataPath { get; set; } = "/data";

    public JellyfinOptions Jellyfin { get; set; } = new();
    public CacheOptions Cache { get; set; } = new();
    public AuthOptions Auth { get; set; } = new();
    public TranscodeOptions Transcode { get; set; } = new();

    /// <summary>Folder with movie-stick.apk and version.json (default: android/ next to the server).</summary>
    public string? AndroidAppPath { get; set; }

    /// <summary>Apps below this version code are asked to update before they can use the server.</summary>
    public int MinAppVersionCode { get; set; }

    public sealed class JellyfinOptions
    {
        /// <summary>Jellyfin as seen from the container (its port on the host).</summary>
        public string Url { get; set; } = "http://host.docker.internal:50010";
    }

    public sealed class CacheOptions
    {
        /// <summary>Transcoded files and images; can be thrown away (/cache in the image).</summary>
        public string Path { get; set; } = "/cache";

        /// <summary>Limit for the transcoded files (spec 4.3).</summary>
        public double MaxGigabytes { get; set; } = 500;
    }

    public sealed class TranscodeOptions
    {
        public string FfmpegPath { get; set; } = "ffmpeg";
        public string FfprobePath { get; set; } = "ffprobe";

        /// <summary>"qsv" (Intel Quick Sync, the server) or "none" (libx265 in software: development, CI).</summary>
        public string HardwareAcceleration { get; set; } = "qsv";

        public string QsvDevice { get; set; } = "/dev/dri/renderD128";
    }

    public sealed class AuthOptions
    {
        /// <summary>Login and Quick Connect starts per minute and client address.</summary>
        public int LoginAttemptsPerMinute { get; set; } = 5;

        /// <summary>How long a Quick Connect code waits for its confirmation.</summary>
        public TimeSpan QuickConnectTimeout { get; set; } = TimeSpan.FromMinutes(10);
    }
}
