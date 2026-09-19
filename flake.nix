{
  description = "Phocid — offline headless music player — reproducible Android build";

  # WHY THIS FLAKE EXISTS
  # `nix develop` gives any machine the EXACT engine that produced the working
  # APK on this host: the same nixpkgs revision the OS itself pins, the same
  # JDK 21, and a fully-owned Android SDK (platform-36 + build-tools 36.0.0 +
  # cmdline-tools, licenses pre-accepted by androidenv). No "works on my
  # machine" drift: the toolchain is pinned in flake.lock, byte-identical.
  #
  # NDK is intentionally NOT included. The JNI payload (libopus.a per ABI) is
  # PREBUILT and committed under app/src/main/jniLibs, so assembling the APK
  # needs no cmake/ninja step. That is what keeps the build reproducible — the
  # Android Gradle Plugin + Gradle wrapper assemble a deterministic-InputStream
  # APK from the same inputs every time.

  inputs = {
    # Same immutable nixpkgs tarball the host NixOS boots with, so the dev
    # shell and the OS share the identical androidenv/JDK. No guessing revisions.
    nixpkgs.url =
      "tarball+https://releases.nixos.org/nixos/unstable/nixos-26.11pre1074086.efe6f071ede9/nixexprs.tar.zst";
    flake-utils.url = "github:numtide/flake-utils";
    flake-utils.inputs.nixpkgs.follows = "nixpkgs";
  };

  outputs = { self, nixpkgs, flake-utils }:
    flake-utils.lib.eachSystem [ "x86_64-linux" "aarch64-linux" ] (system:
      let
        # Pre-accept the Android SDK license via nixpkgs config (NOT an env
        # var): same choice for every user, byte-identical shell.
        pkgs = import nixpkgs { inherit system; config = { allowUnfree = true; android_sdk.accept_license = true; }; };
        androidenv = pkgs.androidenv;

        # The canonical androidenv composition (same API the OS nixpkgs documents
        # — verified against this checkout, not guessed):
        #   platforms / buildToolsVersions selected to match AGP 8.13's defaults,
        #   licenses accepted by androidenv itself.
        androidSdk = (androidenv.composeAndroidPackages {
          cmdLineToolsVersion = "latest";
          platformToolsVersion = "latest";
          buildToolsVersions = [ "36.0.0" ];
          platformVersions = [ "36" ]; # AGP 8.13.2 compileSdk=36 → platform android-36 (36.1 also present but AGP targets 36)
          # NDK deliberately omitted — JNI .a files are committed (see header).
          includeNDK = false;
        }).androidsdk;
      in
      {
        devShells.default = pkgs.mkShell {
          name = "phocid-android";

          packages = with pkgs; [
            androidSdk
            jdk21
          ];

          shellHook = ''
            export ANDROID_HOME="${androidSdk}/libexec/android-sdk"
            export ANDROID_SDK_ROOT="$ANDROID_HOME"
            export JAVA_HOME="${pkgs.jdk21}"
            export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"
            echo "Phocid dev shell — pinned nixpkgs $(grep -oE '[0-9a-f]{40}' ${toString self}/flake.lock 2>/dev/null || echo 'nixos-26.11pre1074086.efe6f071ede9')"
            echo "  JDK:   $($JAVA_HOME/bin/java -version 2>&1 | head -1)"
            echo "  SDK:   $ANDROID_HOME  (platform-36, build-tools 36.0.0)"
            echo "  Build: ./gradlew :app:assembleDebug"
          '';
        };

        packages.default = pkgs.stdenv.mkDerivation {
          pname = "phocid-debug-apk";
          version = "1.0";
          src = self;
          nativeBuildInputs = [ pkgs.jdk21 ];
          buildPhase = ''
            export ANDROID_HOME="${androidSdk}/libexec/android-sdk"
            export ANDROID_SDK_ROOT="$ANDROID_HOME"
            export JAVA_HOME="${pkgs.jdk21}"
            export LOCALPROPS="sdk.dir=$ANDROID_HOME"
            ./gradlew :app:assembleDebug --offline
          '';
          installPhase = ''
            mkdir -p $out
            cp app/build/outputs/apk/debug/app-debug.apk $out/
          '';
        };
      });
}
