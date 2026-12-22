using System.Text.Json;
using MovieStick.Server.Media;

namespace MovieStick.Server;

/// <summary>For trying settings by hand: prints the ffmpeg arguments the server would use, without running them.
/// <c>MovieStick.Server --plan &lt;ffprobe.json&gt; &lt;source&gt; &lt;output&gt; &lt;quality&gt; &lt;languages&gt; [original language] [qsv|none]</c>,
/// with the JSON from <c>ffprobe -print_format json -show_format -show_streams</c>.</summary>
internal static class DevTools
{
    public static int Plan(string[] args)
    {
        var rest = args.SkipWhile(a => a != "--plan").Skip(1).ToArray();
        if (rest.Length < 5)
        {
            Console.Error.WriteLine("--plan <ffprobe.json> <source> <output> <quality> <languages> [original language] [qsv|none]");
            return 2;
        }
        var media = JsonSerializer.Deserialize<FfprobeOutput>(File.ReadAllText(rest[0]))!.ToMediaInfo();
        var profile = QualityProfiles.Find(rest[3]) ?? throw new ArgumentException("quality: small, medium or large");
        var mode = LanguageModes.Parse(rest[4]) ?? throw new ArgumentException("languages: de, de+orig or orig");
        var tracks = TrackSelection.Select(media, mode, rest.ElementAtOrDefault(5));
        var plan = TranscodePlan.Build(media, tracks, profile, rest[1], rest[2], Path.GetFileNameWithoutExtension(rest[1]),
            hardware: rest.ElementAtOrDefault(6) != "none", "/dev/dri/renderD128");
        Console.WriteLine(JsonSerializer.Serialize(plan.Arguments));
        return 0;
    }
}
