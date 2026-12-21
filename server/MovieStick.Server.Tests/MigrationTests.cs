using Microsoft.EntityFrameworkCore;
using Microsoft.Extensions.DependencyInjection;
using MovieStick.Server.Data;

namespace MovieStick.Server.Tests;

public class MigrationTests
{
    [Fact]
    public void ModelHasNoChangesWithoutMigration()
    {
        using var app = new TestApp();
        using var scope = app.Services.CreateScope();
        var db = scope.ServiceProvider.GetRequiredService<MovieStickDb>();
        Assert.False(db.Database.HasPendingModelChanges(), "Model changed without a migration: run dotnet ef migrations add.");
    }
}
