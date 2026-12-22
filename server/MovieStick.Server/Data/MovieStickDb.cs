using Microsoft.EntityFrameworkCore;

namespace MovieStick.Server.Data;

public sealed class MovieStickDb(DbContextOptions<MovieStickDb> options) : DbContext(options)
{
    public DbSet<Device> Devices => Set<Device>();
    public DbSet<Variant> Variants => Set<Variant>();
    public DbSet<Job> Jobs => Set<Job>();
    public DbSet<SyncedProgress> SyncedProgress => Set<SyncedProgress>();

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

        model.Entity<SyncedProgress>(synced =>
        {
            synced.ToTable("synced_progress");
            synced.HasKey(s => new { s.DeviceId, s.ItemId });
            synced.HasOne(s => s.Device).WithMany().HasForeignKey(s => s.DeviceId).OnDelete(DeleteBehavior.Cascade);
        });

        model.Entity<Job>(job =>
        {
            job.ToTable("jobs");
            job.HasKey(j => j.Id);
            // One job per item and device: chosen again, an item is skipped (spec 3.2).
            job.HasIndex(j => new { j.DeviceId, j.ItemId }).IsUnique();
            job.Property(j => j.State).HasConversion<string>().HasMaxLength(16);
            job.HasOne(j => j.Device).WithMany().HasForeignKey(j => j.DeviceId).OnDelete(DeleteBehavior.Cascade);
            job.HasOne(j => j.Variant).WithMany(v => v.Jobs).HasForeignKey(j => j.VariantId).OnDelete(DeleteBehavior.SetNull);
        });
    }
}
