namespace MovieStick.Server;

/// <summary>Commit the image was built from (set by the Dockerfile); "dev" for local builds.</summary>
internal static class BuildInfo
{
    public static string Commit { get; } =
        Environment.GetEnvironmentVariable("MOVIE_STICK_COMMIT") is { Length: > 0 } commit ? commit : "dev";
}
