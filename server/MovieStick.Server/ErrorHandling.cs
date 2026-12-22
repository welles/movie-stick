using Microsoft.EntityFrameworkCore;
using MovieStick.Server.Auth;
using MovieStick.Server.Data;
using MovieStick.Server.Jellyfin;
using MovieStick.Server.Jobs;

namespace MovieStick.Server;

/// <summary>Turns Jellyfin failures into API errors the app understands.</summary>
internal sealed class ErrorHandlingMiddleware(RequestDelegate next, ILogger<ErrorHandlingMiddleware> logger)
{
    public async Task InvokeAsync(HttpContext context, MovieStickDb db, TranscodeQueue queue)
    {
        try
        {
            await next(context);
        }
        catch (JellyfinUnauthorizedException) when (!context.Response.HasStarted)
        {
            // The device's Jellyfin session is gone (deleted in Jellyfin's devices, user disabled, …): log it out here
            // too, so the app asks for a new login.
            if (context.Features.Get<CurrentDevice>() is { } current)
            {
                logger.LogInformation("Jellyfin ended the session of device {Device} ({User}); logging it out", current.Device.Name, current.Device.JellyfinUserName);
                // Only this login: a new login of the same installation in the meantime has its own Jellyfin token.
                await JobLock.RunAsync(async () =>
                {
                    await db.Devices.Where(d => d.Id == current.Device.Id && d.JellyfinToken == current.Device.JellyfinToken).ExecuteDeleteAsync();
                    await queue.DropUnwantedAsync(db);
                });
            }
            context.Response.Clear();
            context.Response.StatusCode = StatusCodes.Status401Unauthorized;
            await context.Response.WriteAsJsonAsync(new ApiError("jellyfin_session_ended", "Bitte neu anmelden."));
        }
        catch (JellyfinUnavailableException e) when (!context.Response.HasStarted)
        {
            logger.LogWarning("{Message}", e.Message);
            context.Response.Clear();
            context.Response.StatusCode = StatusCodes.Status502BadGateway;
            await context.Response.WriteAsJsonAsync(new ApiError("jellyfin_unavailable", "Jellyfin ist gerade nicht erreichbar."));
        }
    }
}
