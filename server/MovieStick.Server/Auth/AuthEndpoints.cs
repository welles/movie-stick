using Microsoft.EntityFrameworkCore;
using MovieStick.Server.Data;
using MovieStick.Server.Jellyfin;
using MovieStick.Server.Jobs;

namespace MovieStick.Server.Auth;

/// <summary>Login with a Jellyfin account, by password or Quick Connect (spec 4.1).</summary>
internal static class AuthEndpoints
{
    public const string LoginRateLimit = "login";

    public sealed record LoginRequest(string DeviceId, string DeviceName, string Username, string Password);
    public sealed record QuickConnectStartRequest(string DeviceId, string DeviceName);
    public sealed record UserInfo(string Id, string Name);
    public sealed record LoginResponse(string Token, UserInfo User);
    public sealed record QuickConnectStartResponse(string Id, string Code);
    /// <summary>Status: "pending", "authenticated" (with token and user) or "expired".</summary>
    public sealed record QuickConnectStateResponse(string Status, string? Token = null, UserInfo? User = null);
    public sealed record MeResponse(UserInfo User, string DeviceName);

    public static void MapAuthEndpoints(this IEndpointRouteBuilder app)
    {
        var auth = app.MapGroup("/api/auth");

        auth.MapPost("/login", async (LoginRequest body, JellyfinClient jellyfin, MovieStickDb db, TimeProvider time, TranscodeQueue queue, CancellationToken ct) =>
        {
            if (Validate(body.DeviceId, body.DeviceName) is { } invalid) return invalid;
            if (string.IsNullOrWhiteSpace(body.Username))
                return Results.BadRequest(new ApiError("invalid_request", "Benutzername fehlt."));

            var device = new JellyfinDevice(body.DeviceId, CleanName(body.DeviceName));
            var result = await jellyfin.AuthenticateByNameAsync(device, body.Username.Trim(), body.Password ?? "", ct);
            if (result is null)
                return Results.Json(new ApiError("invalid_credentials", "Benutzername oder Passwort stimmt nicht."), statusCode: 401);

            return Results.Ok(await RegisterAsync(db, time, jellyfin, queue, device, result, ct));
        }).RequireRateLimiting(LoginRateLimit);

        auth.MapPost("/quickconnect", async (QuickConnectStartRequest body, JellyfinClient jellyfin, QuickConnectRequests requests, CancellationToken ct) =>
        {
            if (Validate(body.DeviceId, body.DeviceName) is { } invalid) return invalid;
            var device = new JellyfinDevice(body.DeviceId, CleanName(body.DeviceName));
            var result = await jellyfin.InitiateQuickConnectAsync(device, ct);
            if (result is null)
                return Results.Json(new ApiError("quick_connect_disabled", "Quick Connect ist in Jellyfin ausgeschaltet."), statusCode: 409);
            return Results.Ok(new QuickConnectStartResponse(requests.Add(device, result.Secret), result.Code));
        }).RequireRateLimiting(LoginRateLimit);

        auth.MapGet("/quickconnect/{id}", async (string id, JellyfinClient jellyfin, QuickConnectRequests requests, MovieStickDb db, TimeProvider time, TranscodeQueue queue, CancellationToken ct) =>
        {
            if (requests.Get(id) is not { } request) return Results.Ok(new QuickConnectStateResponse("expired"));

            var state = await jellyfin.GetQuickConnectStateAsync(request.Device, request.Secret, ct);
            if (state is null)
            {
                requests.Remove(id);
                return Results.Ok(new QuickConnectStateResponse("expired"));
            }
            if (!state.Authenticated) return Results.Ok(new QuickConnectStateResponse("pending"));

            // Of overlapping polls only the one that claims the request logs in; the others answer "pending" (the app
            // polls with one request at a time).
            if (requests.Take(id) is null) return Results.Ok(new QuickConnectStateResponse("pending"));
            AuthenticationResult? result;
            try
            {
                result = await jellyfin.AuthenticateWithQuickConnectAsync(request.Device, request.Secret, ct);
            }
            catch
            {
                // Aborted poll, Jellyfin unreachable, …: the confirmed request stays for the next poll.
                requests.Restore(id, request);
                throw;
            }
            if (result is null) return Results.Ok(new QuickConnectStateResponse("expired"));
            LoginResponse login;
            try
            {
                login = await RegisterAsync(db, time, jellyfin, queue, request.Device, result, ct);
            }
            catch
            {
                // Jellyfin's session exists already; end it, the next poll answers "expired" and the app starts over.
                await jellyfin.LogoutAsync(request.Device with { Token = result.AccessToken }, CancellationToken.None);
                throw;
            }
            return Results.Ok(new QuickConnectStateResponse("authenticated", login.Token, login.User));
        });

        auth.MapGet("/me", (HttpContext context) =>
        {
            var device = context.Device().Device;
            return Results.Ok(new MeResponse(new UserInfo(device.JellyfinUserId, device.JellyfinUserName), device.Name));
        }).RequireAuthorization();

        auth.MapPost("/logout", async (HttpContext context, JellyfinClient jellyfin, MovieStickDb db, TranscodeQueue queue, CancellationToken ct) =>
        {
            var current = context.Device();
            await jellyfin.LogoutAsync(current.Jellyfin, ct);
            await JobLock.RunAsync(async () =>
            {
                db.Devices.Remove(current.Device);
                await db.SaveChangesAsync(ct);
                // Its jobs went with it (cascade).
                await queue.DropUnwantedAsync(db);
            }, ct);
            return Results.NoContent();
        }).RequireAuthorization();
    }

    /// <summary>Stores the device (replacing an earlier login of the same installation) and issues its token.</summary>
    private static async Task<LoginResponse> RegisterAsync(MovieStickDb db, TimeProvider time, JellyfinClient jellyfin, TranscodeQueue queue, JellyfinDevice device, AuthenticationResult result, CancellationToken ct)
    {
        var token = DeviceTokens.Create();
        var now = time.GetUtcNow();
        var entity = await db.Devices.FindAsync([device.DeviceId], ct);
        if (entity is not null && entity.JellyfinUserId != result.User.Id)
        {
            // The installation now belongs to another account: end the old account's Jellyfin session and start the
            // device over, so nothing of the old account (its jobs) carries over.
            await jellyfin.LogoutAsync(new JellyfinDevice(entity.Id, entity.Name, entity.JellyfinToken), ct);
            var old = entity;
            await JobLock.RunAsync(async () =>
            {
                db.Devices.Remove(old);
                await db.SaveChangesAsync(ct);
                await queue.DropUnwantedAsync(db);
            }, ct);
            entity = null;
        }
        if (entity is null)
        {
            entity = new Device
            {
                Id = device.DeviceId,
                Name = device.DeviceName,
                TokenHash = "",
                JellyfinUserId = "",
                JellyfinUserName = "",
                JellyfinToken = "",
                CreatedAt = now,
            };
            db.Devices.Add(entity);
        }
        entity.Name = device.DeviceName;
        entity.TokenHash = DeviceTokens.Hash(token);
        entity.JellyfinUserId = result.User.Id;
        entity.JellyfinUserName = result.User.Name;
        entity.JellyfinToken = result.AccessToken;
        entity.LastSeenAt = now;
        await db.SaveChangesAsync(ct);
        return new LoginResponse(token, new UserInfo(result.User.Id, result.User.Name));
    }

    private static IResult? Validate(string? deviceId, string? deviceName)
    {
        if (string.IsNullOrWhiteSpace(deviceId) || deviceId.Length > 64 || !deviceId.All(c => char.IsAsciiLetterOrDigit(c) || c == '-'))
            return Results.BadRequest(new ApiError("invalid_request", "Geräte-ID fehlt oder ist ungültig."));
        if (string.IsNullOrWhiteSpace(deviceName) || CleanName(deviceName).Length == 0)
            return Results.BadRequest(new ApiError("invalid_request", "Gerätename fehlt."));
        return null;
    }

    /// <summary>Shown in Jellyfin's device list: no control characters, at most 64 characters.</summary>
    internal static string CleanName(string name)
    {
        var clean = new string(name.Where(c => !char.IsControl(c)).ToArray()).Trim();
        return clean.Length > 64 ? clean[..64] : clean;
    }
}
