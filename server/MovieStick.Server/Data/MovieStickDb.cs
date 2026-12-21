using Microsoft.EntityFrameworkCore;

namespace MovieStick.Server.Data;

public sealed class MovieStickDb(DbContextOptions<MovieStickDb> options) : DbContext(options)
{
    public DbSet<Device> Devices => Set<Device>();

    protected override void OnModelCreating(ModelBuilder model)
    {
        model.Entity<Device>(device =>
        {
            device.ToTable("devices");
            device.HasKey(d => d.Id);
            device.HasIndex(d => d.TokenHash).IsUnique();
            device.Property(d => d.Id).HasMaxLength(64);
            device.Property(d => d.Name).HasMaxLength(64);
            device.Property(d => d.TokenHash).HasMaxLength(64);
            device.Property(d => d.JellyfinUserId).HasMaxLength(64);
            device.Property(d => d.JellyfinUserName).HasMaxLength(256);
            device.Property(d => d.JellyfinToken).HasMaxLength(256);
        });
    }
}
