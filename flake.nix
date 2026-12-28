{
  description = "sotohp - manage, annotate and search a huge number of photos";

  inputs = {
    nixstable.url      = "github:NixOS/nixpkgs/nixos-26.11";
    nixunstable.url    = "github:nixos/nixpkgs/nixos-unstable";
    flake-utils.url    = "github:numtide/flake-utils";
  };
  outputs = { self, nixstable, nixunstable, flake-utils }:
    (flake-utils.lib.eachDefaultSystem (system:
    let
      stable = import nixstable {
        inherit system;
        config.allowUnfree = true;
      };
      unstable = import nixunstable {
        inherit system;
        config.allowUnfree = true;
      };
      lib = stable.lib;

      jdk = stable.jdk25;

      sbt = stable.sbt.override {
        jre = jdk;
      };
      scl = unstable.scala-cli.override {
        jre = jdk;
      };
      mvn = stable.maven.override {
        jdk_headless = jdk;
      };
      mill = unstable.mill.override {
        jre = jdk;
      };

      # The JVM options LMDB needs (see build.mill)
      jvmOptions = [
        "--enable-native-access=ALL-UNNAMED"
        "--add-opens" "java.base/java.nio=ALL-UNNAMED"
        "--add-opens" "java.base/sun.nio.ch=ALL-UNNAMED"
      ];

      version = "1.1.0-${self.shortRev or self.dirtyShortRev or "dirty"}";

      # ---------------------------------------------------------------------------------------------
      # The API, built by mill offline from a coursier cache fetched once with a fixed hash. The name
      # of that cache holds the hash of build.mill : a changed dependency cannot hide behind the
      # store. After a dependency change, `nix build .#deps` prints the new outputHash.
      apiSrc = lib.fileset.toSource {
        root = ./.;
        fileset = lib.fileset.unions [ ./build.mill ./modules ./user-interfaces ];
      };

      millEnv = ''
        export HOME=$TMPDIR
        export JAVA_HOME=${jdk.home}
        export MILL_OUTPUT_DIR=$TMPDIR/out
      '';

      deps = stable.stdenvNoCC.mkDerivation {
        name = "sotohp-deps-${builtins.substring 0 12 (builtins.hashFile "sha256" ./build.mill)}";
        src = apiSrc;
        nativeBuildInputs = [ mill jdk ];
        buildPhase = ''
          ${millEnv}
          export COURSIER_CACHE=$out
          # every module resolves its own dependencies, and the compiler bridge is only fetched by a
          # compilation : the build itself, once, is what fetches all of them
          mill --no-server --ticker false user-interfaces.api.assembly
        '';
        installPhase = ''
          # coursier's own bookkeeping, written with dates
          find $out -name '*.lock' -o -name '.*.checked' -o -name '*.lastUpdated' -o -name '.links' | xargs rm -rf
        '';
        dontFixup = true;
        outputHashMode = "recursive";
        outputHashAlgo = "sha256";
        outputHash = "sha256-K2vATyX5eVgrwf5lXGlcasAPmV9yrqCoxIUYeobzWbo=";
      };

      api = stable.stdenvNoCC.mkDerivation {
        pname = "sotohp-api";
        inherit version;
        src = apiSrc;
        nativeBuildInputs = [ mill jdk ];
        buildPhase = ''
          ${millEnv}
          cp -r ${deps} $TMPDIR/coursier
          chmod -R u+w $TMPDIR/coursier
          export COURSIER_CACHE=$TMPDIR/coursier
          mill --no-server --ticker false --offline user-interfaces.api.assembly
        '';
        installPhase = ''
          install -Dm644 $MILL_OUTPUT_DIR/user-interfaces/api/assembly.dest/out.jar $out/sotohp-api.jar
        '';
      };

      # ---------------------------------------------------------------------------------------------
      # The classic web user interface, a Next.js static export served by the API at /
      ui = stable.buildNpmPackage {
        pname = "sotohp-ui";
        inherit version;
        src = lib.fileset.toSource {
          root = ./.;
          fileset = lib.fileset.unions [
            ./docs/sotohp-api-docs.json  # the API types are generated from it (prebuild)
            (lib.fileset.difference ./frontend-user-interface (lib.fileset.unions (map lib.fileset.maybeMissing [
              ./frontend-user-interface/node_modules
              ./frontend-user-interface/out
              ./frontend-user-interface/.next
              ./frontend-user-interface/frontend-user-interface-dist
              ./frontend-user-interface/tsconfig.tsbuildinfo
            ])))
          ];
        };
        sourceRoot = "source/frontend-user-interface";
        npmDepsHash = "sha256-iLOhP1p8QTuNWxARGmVLv2F0vaeF1xoThCINKggLS2I=";
        env.NEXT_TELEMETRY_DISABLED = "1";
        installPhase = ''
          cp -r out $out
        '';
      };

      # The web app, for every device, served by the API at /app/
      webApp = stable.buildNpmPackage {
        pname = "sotohp-web-app";
        inherit version;
        src = lib.fileset.toSource {
          root = ./.;
          fileset = lib.fileset.unions [
            ./docs/sotohp-api-docs.json  # the API types are generated from it (prebuild)
            (lib.fileset.difference ./web-app (lib.fileset.unions (map lib.fileset.maybeMissing [
              ./web-app/node_modules
              ./web-app/dist
              ./web-app/src/lib/api-types.ts
            ])))
          ];
        };
        sourceRoot = "source/web-app";
        npmDepsHash = "sha256-oLvTitCcXWxT1PoDnve6k4wxQ3UZYGd/+wKGJ2+x1LI=";
        doCheck = true;
        checkPhase = "npm test";
        installPhase = ''
          cp -r dist $out
        '';
      };

      # ---------------------------------------------------------------------------------------------
      package = stable.stdenvNoCC.mkDerivation {
        pname = "sotohp";
        inherit version;
        dontUnpack = true;
        nativeBuildInputs = [ stable.makeWrapper ];
        installPhase = ''
          install -Dm644 ${api}/sotohp-api.jar $out/share/sotohp/sotohp-api.jar
          # copied : the API only serves the files really inside its folder, not links leaving it
          cp -r --no-preserve=mode ${ui} $out/share/sotohp/ui
          cp -r --no-preserve=mode ${webApp} $out/share/sotohp/ui/app
          # magick : the photos formats java cannot read (HEIC...)
          makeWrapper ${jdk}/bin/java $out/bin/sotohp \
            --add-flags "${lib.concatStringsSep " " jvmOptions}" \
            --add-flags "\$SOTOHP_JAVA_OPTS" \
            --add-flags "-jar $out/share/sotohp/sotohp-api.jar" \
            --set-default PHOTOS_CLIENT_RESOURCES_PATH $out/share/sotohp/ui \
            --prefix PATH : ${lib.makeBinPath [ stable.imagemagick ]}
        '';
        meta.mainProgram = "sotohp";
      };
    in
    {
      packages = {
        default = package;
        inherit deps api ui;
        web-app = webApp;
      };

      devShells.default = stable.mkShell {
        packages = [
          unstable.opencode      # The AI Agent
          unstable.claude-code

          stable.imagemagick     # For HEIF image processing

          # Scala Development
          jdk              # Java Runtime
          sbt              # Build Tool
          mill             # Build Tool
          scl              # Build Tool
          stable.scalafmt  # Formatter
          stable.protobuf  # Provides native protoc compiler
        ];

        shellHook = ''
            echo "🤖 Dev Environment Loaded"
        '';
      };
    }
  ))
  // {
    # ---------------------------------------------------------------------------------------------------
    # nixos service integration, system independent
    nixosModules.default = { config, pkgs, lib, ... }:
    let
      cfg = config.services.sotohp;
    in {
      options.services.sotohp = {
        enable = lib.mkEnableOption "sotohp";
        package = lib.mkOption {
          type = lib.types.package;
          description = "The sotohp package to run";
          default = self.packages.${pkgs.stdenv.hostPlatform.system}.default;
        };
        user = lib.mkOption {
          type = lib.types.str;
          description = "User running the service, it must be able to read the photos";
        };
        group = lib.mkOption {
          type = lib.types.nullOr lib.types.str;
          description = "Group of the service, the user's primary group when null";
          default = null;
        };
        port = lib.mkOption {
          type = lib.types.port;
          description = "Listening port (every network interface)";
          default = 8080;
        };
        openFirewall = lib.mkOption {
          type = lib.types.bool;
          description = "Open the listening port in the firewall";
          default = false;
        };
        dataDirectory = lib.mkOption {
          type = lib.types.str;
          description = "Holds the LMDB database (lmdb/) and the cache of miniatures, normalized photos, geonames... (cache/)";
          default = "/var/lib/sotohp";
        };
        lockDirectory = lib.mkOption {
          type = lib.types.str;
          description = "Directory the photos are searched under, locked during a synchronization";
          default = "/data/ALBUMS";
        };
        geonamesCountryFiles = lib.mkOption {
          type = lib.types.listOf lib.types.str;
          description = "The geonames countries files, for the places of the photos";
          default = [ ];
          example = [ "FR.txt" "DE.txt" ];
        };
        environment = lib.mkOption {
          type = lib.types.attrsOf lib.types.str;
          description = "Other settings (PHOTOS_* environment variables, see the reference.conf files)";
          default = { };
        };
        environmentFile = lib.mkOption {
          type = lib.types.nullOr lib.types.str;
          description = "File of secrets (PHOTOS_ELASTIC_PASSWORD, PHOTOS_ERAHS_TOKEN...), kept out of the store";
          default = null;
        };
        javaOptions = lib.mkOption {
          type = lib.types.str;
          description = "JVM options, besides the ones LMDB needs";
          default = "-Xms512m -Xmx4g";
        };
      };

      config = lib.mkIf cfg.enable {
        networking.firewall.allowedTCPPorts = lib.optional cfg.openFirewall cfg.port;
        systemd.tmpfiles.rules = [
          "d ${cfg.dataDirectory} 0700 ${cfg.user} - -"
          "d ${cfg.dataDirectory}/lmdb 0700 ${cfg.user} - -"
          "d ${cfg.dataDirectory}/cache 0700 ${cfg.user} - -"
        ];
        systemd.services.sotohp = {
          description = "sotohp photos service";
          after = [ "network-online.target" ];
          wants = [ "network-online.target" ];
          wantedBy = [ "multi-user.target" ];
          environment = {
            PHOTOS_LISTENING_PORT = toString cfg.port;
            PHOTOS_DATABASE_PATH = "${cfg.dataDirectory}/lmdb";
            PHOTOS_CACHE_DIRECTORY = "${cfg.dataDirectory}/cache";
            PHOTOS_GEONAMES_DIRECTORY = "${cfg.dataDirectory}/cache/geonames";
            PHOTOS_FILE_SYSTEM_SEARCH_LOCK_DIRECTORY = cfg.lockDirectory;
            SOTOHP_JAVA_OPTS = cfg.javaOptions;
            # the native libraries some dependencies extract at first use (formerly DJL's engines)
            LD_LIBRARY_PATH = lib.makeLibraryPath [ pkgs.stdenv.cc.cc.lib pkgs.zlib ];
            # the file names of the photos are UTF-8 : without it, the accented ones cannot be read
            LANG = "C.UTF-8";
          } // lib.optionalAttrs (cfg.geonamesCountryFiles != [ ]) {
            PHOTOS_GEONAMES_COUNTRY_FILES = lib.concatStringsSep "," cfg.geonamesCountryFiles;
          } // cfg.environment;
          serviceConfig = {
            ExecStart = lib.getExe cfg.package;
            User = cfg.user;
            Restart = "on-failure";
            # a large LMDB database, memory mapped
            LimitNOFILE = 65536;
          } // lib.optionalAttrs (cfg.group != null) {
            Group = cfg.group;
          } // lib.optionalAttrs (cfg.environmentFile != null) {
            EnvironmentFile = cfg.environmentFile;
          };
        };
      };
    };
  };
}
