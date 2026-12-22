using System.Threading.RateLimiting;
using Microsoft.AspNetCore.RateLimiting;
using Microsoft.EntityFrameworkCore;
using MovieStick.Server;
using MovieStick.Server.Auth;
using MovieStick.Server.Data;
using MovieStick.Server.Jellyfin;
using MovieStick.Server.Jobs;
using MovieStick.Server.Library;
using MovieStick.Server.Media;

// The image has neither curl nor wget: Docker's health check runs the server binary itself.
if (args.Contains("--healthcheck"))
{
    return await HealthCheck.RunAsync();
}
if (args.Contains("--plan"))
{
    return DevTools.Plan(args);
}

var builder = WebApplication.CreateBuilder(args);
var options = builder.Configuration.GetSection(MovieStickOptions.Section).Get<MovieStickOptions>() ?? new MovieStickOptions();
builder.Services.Configure<MovieStickOptions>(builder.Configuration.GetSection(MovieStickOptions.Section));
// Relative paths (local development) are taken from the working directory; files are served by absolute path.
options.DataPath = Path.GetFullPath(options.DataPath);
builder.Services.PostConfigure<MovieStickOptions>(o =>
{
    o.DataPath = Path.GetFullPath(o.DataPath);
    o.Cache.Path = Path.GetFullPath(o.Cache.Path);
});
builder.Services.AddSingleton(TimeProvider.System);

Directory.CreateDirectory(options.DataPath);
builder.Services.AddDbContext<MovieStickDb>(db =>
    db.UseSqlite($"Data Source={Path.Combine(options.DataPath, "movie-stick.db")}"));

builder.Services.AddHttpClient<JellyfinClient>(http =>
{
    http.BaseAddress = new Uri(options.Jellyfin.Url.TrimEnd('/') + "/");
    http.Timeout = TimeSpan.FromSeconds(30);
});
builder.Services.AddSingleton<QuickConnectRequests>();
builder.Services.AddScoped<ImageCache>();
builder.Services.AddSingleton<MovieStick.Server.App.AndroidApp>();
builder.Services.AddSingleton<MediaProbe>();
builder.Services.AddScoped<Transcoder>();
builder.Services.AddScoped<CacheCleaner>();
builder.Services.AddScoped<JobPlanner>();
builder.Services.AddSingleton<TranscodeQueue>();
builder.Services.AddHostedService(services => services.GetRequiredService<TranscodeQueue>());

builder.Services.AddAuthentication(DeviceAuthenticationHandler.SchemeName)
    .AddScheme<Microsoft.AspNetCore.Authentication.AuthenticationSchemeOptions, DeviceAuthenticationHandler>(DeviceAuthenticationHandler.SchemeName, null);
builder.Services.AddAuthorization();

builder.Services.AddRateLimiter(limiter =>
{
    limiter.RejectionStatusCode = StatusCodes.Status429TooManyRequests;
    limiter.AddPolicy(AuthEndpoints.LoginRateLimit, context => RateLimitPartition.GetFixedWindowLimiter(
        context.Connection.RemoteIpAddress?.ToString() ?? "",
        _ => new FixedWindowRateLimiterOptions
        {
            PermitLimit = options.Auth.LoginAttemptsPerMinute,
            Window = TimeSpan.FromMinutes(1),
            QueueLimit = 0,
        }));
    limiter.OnRejected = (context, ct) => new ValueTask(context.HttpContext.Response.WriteAsJsonAsync(
        new ApiError("too_many_attempts", "Zu viele Versuche. Bitte eine Minute warten."), ct));
});

var app = builder.Build();

using (var scope = app.Services.CreateScope())
{
    scope.ServiceProvider.GetRequiredService<MovieStickDb>().Database.Migrate();
}

app.UseMiddleware<ErrorHandlingMiddleware>();
app.UseAuthentication();
app.UseAuthorization();
app.UseRateLimiter();

app.MapGet("/healthz", () => Results.Ok(new { status = "ok", version = BuildInfo.Commit }));
app.MapAuthEndpoints();
MovieStick.Server.App.AppEndpoints.MapAppEndpoints(app);
app.MapLibraryEndpoints();
MovieStick.Server.Progress.ProgressEndpoints.MapProgressEndpoints(app);
app.MapJobEndpoints();

app.Run();
return 0;

public partial class Program;
