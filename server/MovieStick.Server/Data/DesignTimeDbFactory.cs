using Microsoft.EntityFrameworkCore;
using Microsoft.EntityFrameworkCore.Design;

namespace MovieStick.Server.Data;

/// <summary>For <c>dotnet ef migrations add</c>, without starting the host.</summary>
internal sealed class DesignTimeDbFactory : IDesignTimeDbContextFactory<MovieStickDb>
{
    public MovieStickDb CreateDbContext(string[] args) =>
        new(new DbContextOptionsBuilder<MovieStickDb>().UseSqlite("Data Source=design.db").Options);
}
