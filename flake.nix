{
  description = "Movie Stick – Jellyfin movies and shows on a USB stick for offline viewing (server + Android app)";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  };

  outputs = { nixpkgs, ... }:
    let
      systems = [ "x86_64-linux" "aarch64-linux" ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f (import nixpkgs {
        inherit system;
        config = {
          # Only needed for the Android SDK in the dev shell (androidenv bundles several unfree zips).
          allowUnfree = true;
          android_sdk.accept_license = true;
        };
      }));

      androidSdkFor = pkgs: (pkgs.androidenv.composeAndroidPackages {
        platformVersions = [ "37" ];
        buildToolsVersions = [ "36.0.0" "37.0.0" ];
        includeEmulator = false;
        includeSystemImages = false;
        includeNDK = false;
      }).androidsdk;

      dotnetEnv = pkgs: {
        DOTNET_CLI_TELEMETRY_OPTOUT = "1";
        DOTNET_ROOT = "${pkgs.dotnet-sdk_10}/share/dotnet";
      };
    in
    {
      devShells = forAllSystems (pkgs:
        let
          jdk = pkgs.jdk21;
          androidSdk = androidSdkFor pkgs;
        in
        {
          # Server: .NET and ffmpeg (software encoding for tests; the image brings jellyfin-ffmpeg with QSV).
          default = pkgs.mkShell ({
            packages = [ pkgs.dotnet-sdk_10 pkgs.ffmpeg ];
          } // dotnetEnv pkgs);

          # Android app (and the server): `nix develop .#android`
          android = pkgs.mkShell ({
            packages = [ pkgs.dotnet-sdk_10 pkgs.ffmpeg jdk androidSdk ];
            JAVA_HOME = jdk.home;
            ANDROID_HOME = "${androidSdk}/libexec/android-sdk";
            ANDROID_SDK_ROOT = "${androidSdk}/libexec/android-sdk";
            # The aapt2 binary AGP downloads from Maven is not NixOS-compatible; use the SDK's one.
            GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${androidSdk}/libexec/android-sdk/build-tools/37.0.0/aapt2";
          } // dotnetEnv pkgs);
        });
    };
}
