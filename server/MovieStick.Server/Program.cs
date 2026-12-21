using MovieStick.Server;

// The image has neither curl nor wget: Docker's health check runs the server binary itself.
if (args.Contains("--healthcheck"))
{
    return await HealthCheck.RunAsync();
}

var builder = WebApplication.CreateBuilder(args);
var app = builder.Build();

app.MapGet("/healthz", () => Results.Ok(new { status = "ok", version = BuildInfo.Commit }));

app.Run();
return 0;

public partial class Program;
