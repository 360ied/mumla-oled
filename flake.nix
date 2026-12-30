{
  description = "Mumla OLED Android development environment";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  };

  outputs =
    { self, nixpkgs }:
    let
      systems = [
        "x86_64-linux"
        "aarch64-linux"
        "x86_64-darwin"
        "aarch64-darwin"
      ];
      forAllSystems = nixpkgs.lib.genAttrs systems;
    in
    {
      # Only scripts/emulator.py uses these. The emulator SDK is a few GB, so it
      # stays out of the dev shell and never affects ANDROID_HOME. The script
      # reads the API level from the system image in here.
      packages.x86_64-linux =
        let
          pkgs = import nixpkgs {
            system = "x86_64-linux";
            config = {
              allowUnfree = true;
              android_sdk.accept_license = true;
            };
          };
        in
        {
          emulator-sdk =
            (pkgs.androidenv.composeAndroidPackages {
              platformVersions = [ "35" ];
              buildToolsVersions = [ ];
              includeNDK = false;
              includeEmulator = true;
              includeSystemImages = true;
              systemImageTypes = [ "google_apis" ];
              abiVersions = [ "x86_64" ];
            }).androidsdk;
          murmur = pkgs.murmur;
        };

      devShells = forAllSystems (
        system:
        let
          pkgs = import nixpkgs {
            inherit system;
            config = {
              allowUnfree = true;
              android_sdk.accept_license = true;
            };
          };

          # Centralized Android SDK and NDK configuration
          androidConfig = {
            # AGP 9.0 requires Build-Tools 36.0.0 (minimum per its compat table);
            # adopted with the AGP 9 toolchain (was 35.0.0). aapt2Path below
            # follows this version automatically.
            buildToolsVersion = "36.0.0";
            platformVersions = [ "37" ];
            abiVersions = [
              "x86_64"
              "arm64-v8a"
            ];
            ndkVersion = builtins.replaceStrings ["\n"] [""] (builtins.readFile ./gradle/ndk.version); # Single source: gradle/ndk.version
          };

          androidComposition = pkgs.androidenv.composeAndroidPackages {
            buildToolsVersions = [ androidConfig.buildToolsVersion ];
            inherit (androidConfig) platformVersions abiVersions;
            includeNDK = true;
            ndkVersions = [ androidConfig.ndkVersion ];
            useGoogleAPIs = false;
          };

          androidSdk = androidComposition.androidsdk;
          androidSdkRoot = "${androidSdk}/libexec/android-sdk";
          ndkRoot = "${androidSdkRoot}/ndk/${androidConfig.ndkVersion}";
          aapt2Path = "${androidSdkRoot}/build-tools/${androidConfig.buildToolsVersion}/aapt2";
          jdk = pkgs.jdk21;
        in
        {
          default = pkgs.mkShell {
            name = "mumla-oled-dev-shell";

            buildInputs = [
              jdk
              pkgs.gradle
              pkgs.protobuf
              pkgs.nanopb
              pkgs.git
              pkgs.python3
              pkgs.ccache
              pkgs.markdownlint-cli
              pkgs.cmark
              pkgs.cmark-gfm
              # Target-architecture murmur interop harness (step 1):
              # provides `mumble-server` for scripts/test_interop.sh.
              # Linux-only: mumble-server is not verified on darwin, so the
              # dev shell stays evaluable there without it (test_interop.sh
              # fail-closes with a clear message when the binary is missing).
            ] ++ pkgs.lib.optionals pkgs.stdenv.hostPlatform.isLinux [
              pkgs.murmur
            ] ++ [
              androidSdk
            ];

            JAVA_HOME = "${jdk.home}";
            ANDROID_HOME = androidSdkRoot;
            ANDROID_SDK_ROOT = androidSdkRoot;
            ANDROID_NDK_ROOT = ndkRoot;
            ANDROID_NDK_HOME = ndkRoot;
            NDK_HOME = ndkRoot;
            NDK_CCACHE = "${pkgs.ccache}/bin/ccache";
            GRADLE_OPTS = "-Dorg.gradle.project.android.aapt2FromMavenOverride=${aapt2Path}";

            shellHook = ''
              REPO_ROOT="$(git rev-parse --path-format=absolute --git-common-dir 2>/dev/null | sed -E 's#/\.git(/.*)?$##')"
              if [ -z "$REPO_ROOT" ] || [ ! -d "$REPO_ROOT" ]; then
                REPO_ROOT="''${PWD}"
              fi
              export GRADLE_USER_HOME="''${REPO_ROOT}/.gradle-home"
              export ANDROID_USER_HOME="''${REPO_ROOT}/.gradle-home/android"
              export CCACHE_DIR="''${REPO_ROOT}/.gradle-home/ccache"
              # Keep in sync: build.gradle cmake version, test_native_audio.sh fallback.
              export PATH="${androidSdkRoot}/cmake/4.1.2/bin:$PATH"
              # No CCACHE_BASEDIR here: it would freeze at shell entry and go
              # stale across worktrees, fragmenting the shared cache.
              # libraries/humla/.../CMakeLists.txt pins base_dir per checkout
              # (launcher KEY=VALUE outranks env) for all C/C++ builds, NDK
              # and host alike.
              export CCACHE_NOHASHDIR=1
              echo "Mumla OLED Development Environment Loaded"
              echo "Java Version: $(${jdk}/bin/java -version 2>&1 | head -n 1)"
              echo "ANDROID_HOME: $ANDROID_HOME"
              echo "GRADLE_USER_HOME: $GRADLE_USER_HOME"
            '';
          };
        }
      );
    };
}
