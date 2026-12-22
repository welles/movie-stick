using Microsoft.EntityFrameworkCore;

namespace MovieStick.Server.Data;

public sealed class MovieStickDb(DbContextOptions<MovieStickDb> options) : DbContext(options)
{
    public DbSet<Device> Devices => Set<Device>();
    public DbSet<Variant> Variants => Set<Variant>();
    public DbSet<Job> Jobs => Set<Job>();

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

        model.Entity<Variant>(variant =>
        {
            variant.ToTable("variants");
            variant.HasKey(v => v.Id);
            variant.HasIndex(v => new { v.ItemId, v.Quality, v.Languages, v.ProfileVersion }).IsUnique();
            variant.HasIndex(v => v.State);
            variant.Property(v => v.State).HasConversion<string>().HasMaxLength(16);
        });

        model.Entity<Job>(job =>
        {
            job.ToTable("jobs");
            job.HasKey(j => j.Id);
            job.HasIndex(j => new { j.DeviceId, j.ItemId });
            job.Property(j => j.State).HasConversion<string>().HasMaxLength(16);
            job.HasOne(j => j.Device).WithMany().HasForeignKey(j => j.DeviceId).OnDelete(DeleteBehavior.Cascade);
            job.HasOne(j => j.Variant).WithMany(v => v.Jobs).HasForeignKey(j => j.VariantId).OnDelete(DeleteBehavior.SetNull);
        });
    }
}
