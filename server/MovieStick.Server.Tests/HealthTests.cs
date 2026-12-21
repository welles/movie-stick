using System.Net;

namespace MovieStick.Server.Tests;

public class HealthTests
{
    [Fact]
    public async Task HealthzAnswersOkWithoutLogin()
    {
        using var app = new TestApp();
        using var response = await app.CreateClient().GetAsync("/healthz");
        Assert.Equal(HttpStatusCode.OK, response.StatusCode);
    }
}
