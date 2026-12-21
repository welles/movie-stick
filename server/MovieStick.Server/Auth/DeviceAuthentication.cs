using System.Security.Claims;
using System.Text.Encodings.Web;
using Microsoft.AspNetCore.Authentication;
using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.Options;
using MovieStick.Server.Data;
using MovieStick.Server.Jellyfin;

namespace MovieStick.Server.Auth;

/// <summary>Checks the device token (<c>Authorization: Bearer …</c>) against the registered devices.</summary>
internal sealed class DeviceAuthenticationHandler(
    IOptionsMonitor<AuthenticationSchemeOptions> options,
    ILoggerFactory logger,
    UrlEncoder encoder,
    MovieStickDb db,
    TimeProvider time)
    : AuthenticationHandler<AuthenticationSchemeOptions>(options, logger, encoder)
{
    public const string SchemeName = "Device";

    protected override async Task<AuthenticateResult> HandleAuthenticateAsync()
    {
        var header = Request.Headers.Authorization.ToString();
        if (!header.StartsWith("Bearer ", StringComparison.OrdinalIgnoreCase)) return AuthenticateResult.NoResult();
        var token = header["Bearer ".Length..].Trim();
        if (token.Length == 0) return AuthenticateResult.NoResult();

        var hash = DeviceTokens.Hash(token);
        var device = await db.Devices.SingleOrDefaultAsync(d => d.TokenHash == hash, Context.RequestAborted);
        if (device is null) return AuthenticateResult.Fail("Unknown device token.");

        // Updated at most once a minute, not on every image request.
        var now = time.GetUtcNow();
        if (now - device.LastSeenAt > TimeSpan.FromMinutes(1))
        {
            device.LastSeenAt = now;
            await db.SaveChangesAsync(Context.RequestAborted);
        }

        Context.Features.Set(new CurrentDevice(device));
        var identity = new ClaimsIdentity(
            [new Claim(ClaimTypes.NameIdentifier, device.Id), new Claim(ClaimTypes.Name, device.JellyfinUserName)], SchemeName);
        return AuthenticateResult.Success(new AuthenticationTicket(new ClaimsPrincipal(identity), SchemeName));
    }

    protected override Task HandleChallengeAsync(AuthenticationProperties properties)
    {
        Response.StatusCode = StatusCodes.Status401Unauthorized;
        return Response.WriteAsJsonAsync(new ApiError("not_logged_in", "Bitte anmelden."));
    }
}

/// <summary>The authenticated device of the request.</summary>
public sealed record CurrentDevice(Device Device)
{
    public JellyfinDevice Jellyfin => new(Device.Id, Device.Name, Device.JellyfinToken);
    public string UserId => Device.JellyfinUserId;
}

public static class CurrentDeviceExtensions
{
    public static CurrentDevice Device(this HttpContext context) =>
        context.Features.Get<CurrentDevice>() ?? throw new InvalidOperationException("Endpoint is not authenticated.");
}

/// <summary>Error body of the API: a stable code for the app and a German message to show.</summary>
public sealed record ApiError(string Error, string Message);
