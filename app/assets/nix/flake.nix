{
  description = "Oronix per-instance Nix GUI runtime base";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
  };

  outputs =
    { nixpkgs, ... }:
    let
      lib = nixpkgs.lib;
      systems = [
        "aarch64-linux"
        "x86_64-linux"
      ];
      forAllSystems =
        f: lib.genAttrs systems (system: f system (import nixpkgs { inherit system; }));
    in
    {
      packages = forAllSystems (
        system: pkgs:
        let
          opengl-driver = pkgs.buildEnv {
            name = "oronix-opengl-driver";
            paths = [ pkgs.mesa ];
            pathsToLink = [
              "/lib"
              "/share/glvnd"
              "/share/vulkan"
              "/share/drirc.d"
            ];
          };

          fonts-conf = pkgs.writeText "oronix-fonts.conf" ''
            <?xml version="1.0"?>
            <!DOCTYPE fontconfig SYSTEM "urn:fontconfig:fonts.dtd">
            <fontconfig>
              <dir>/usr/share/fonts/android</dir>
              <dir>~/.nix-profile/share/fonts</dir>
              <dir>~/.local/state/oronix/runtime/share/fonts</dir>
              <dir>/root/.nix-profile/share/fonts</dir>
              <dir>/root/.local/state/oronix/runtime/share/fonts</dir>
              <dir>/usr/share/fonts</dir>
              <dir>/root/.local/share/fonts</dir>
              <dir prefix="xdg">fonts</dir>
              <cachedir prefix="xdg">fontconfig</cachedir>
              <cachedir>/root/.cache/fontconfig</cachedir>
              <include ignore_missing="yes">${pkgs.fontconfig.out}/etc/fonts/conf.d</include>
              <!-- Reject Android specialty/clock/small-caps fonts so missing-font fallbacks never render ALL CAPS or clock glyphs. -->
              <selectfont>
                <rejectfont>
                  <glob>/usr/share/fonts/android/CarroisGothicSC*</glob>
                  <glob>/usr/share/fonts/android/AndroidClock*</glob>
                  <glob>/usr/share/fonts/android/Clockopia*</glob>
                  <glob>/usr/share/fonts/android/ComingSoon*</glob>
                  <glob>/usr/share/fonts/android/DancingScript*</glob>
                  <pattern>
                    <patelt name="family"><string>Carrois Gothic SC</string></patelt>
                  </pattern>
                </rejectfont>
              </selectfont>
              <!-- Metric-compatible and Android fallbacks for common Windows Office fonts. -->
              <alias binding="same">
                <family>Calibri</family>
                <accept>
                  <family>Carlito</family>
                  <family>Noto Sans</family>
                  <family>Roboto</family>
                  <family>Noto Sans CJK SC</family>
                </accept>
              </alias>
              <alias binding="same">
                <family>Cambria</family>
                <accept>
                  <family>Caladea</family>
                  <family>Noto Serif</family>
                  <family>Noto Serif CJK SC</family>
                </accept>
              </alias>
              <alias binding="same">
                <family>Arial</family>
                <accept>
                  <family>Liberation Sans</family>
                  <family>Noto Sans</family>
                  <family>Roboto</family>
                  <family>Noto Sans CJK SC</family>
                </accept>
              </alias>
              <alias binding="same">
                <family>Helvetica</family>
                <accept>
                  <family>Liberation Sans</family>
                  <family>Noto Sans</family>
                  <family>Roboto</family>
                  <family>Noto Sans CJK SC</family>
                </accept>
              </alias>
              <alias binding="same">
                <family>Times New Roman</family>
                <accept>
                  <family>Liberation Serif</family>
                  <family>Noto Serif</family>
                  <family>Noto Serif CJK SC</family>
                </accept>
              </alias>
              <alias binding="same">
                <family>Times</family>
                <accept>
                  <family>Liberation Serif</family>
                  <family>Noto Serif</family>
                  <family>Noto Serif CJK SC</family>
                </accept>
              </alias>
              <alias binding="same">
                <family>Courier New</family>
                <accept>
                  <family>Liberation Mono</family>
                  <family>DejaVu Sans Mono</family>
                  <family>Droid Sans Mono</family>
                  <family>Noto Sans Mono</family>
                  <family>Noto Sans Mono CJK SC</family>
                </accept>
              </alias>
              <alias binding="same">
                <family>Courier</family>
                <accept>
                  <family>Liberation Mono</family>
                  <family>DejaVu Sans Mono</family>
                  <family>Droid Sans Mono</family>
                  <family>Noto Sans Mono</family>
                  <family>Noto Sans Mono CJK SC</family>
                </accept>
              </alias>
              <!-- Strong-bind generic families so fontconfig picks Latin + SC instead of defaulting to CJK KR. -->
              <match target="pattern">
                <test qual="any" name="family"><string>sans-serif</string></test>
                <edit name="family" mode="prepend" binding="strong">
                  <string>Noto Sans</string>
                  <string>Roboto</string>
                  <string>Noto Sans CJK SC</string>
                </edit>
              </match>
              <match target="pattern">
                <test qual="any" name="family"><string>serif</string></test>
                <edit name="family" mode="prepend" binding="strong">
                  <string>Noto Serif</string>
                  <string>Noto Serif CJK SC</string>
                </edit>
              </match>
              <!-- Strong-bind monospace families so LANG=zh_CN does not promote proportional Noto Sans CJK SC ahead of them. -->
              <match target="pattern">
                <test qual="any" name="family"><string>monospace</string></test>
                <edit name="family" mode="prepend" binding="strong">
                  <string>JetBrains Mono</string>
                  <string>Droid Sans Mono</string>
                  <string>Noto Sans Mono</string>
                  <string>Noto Sans Mono CJK SC</string>
                </edit>
              </match>
              <alias>
                <family>monospace</family>
                <prefer>
                  <family>Noto Sans CJK SC</family>
                </prefer>
              </alias>
            </fontconfig>
          '';

          # Common shared libs exposed via nix-ld for unpatched ELFs (IDE extensions, uv/bun, wheels).
          nix-ld-libraries = pkgs.buildEnv {
            name = "oronix-nix-ld-libraries";
            pathsToLink = [ "/lib" ];
            extraPrefix = "/share/nix-ld";
            ignoreCollisions = true;
            paths = map lib.getLib (
              with pkgs;
              [
                stdenv.cc.cc
                zlib
                zstd
                openssl
                curl
                expat
                attr
                libssh
                bzip2
                libxml2
                acl
                libsodium
                util-linux
                xz
                systemdLibs
                libffi
                icu
                sqlite
              ]
            );
            postBuild = ''
              mkdir -p "$out/share/nix-ld/lib"
              ln -sfn ${pkgs.stdenv.cc.bintools.dynamicLinker} "$out/share/nix-ld/lib/ld.so"
            '';
          };

          # Extract only the PulseAudio ALSA modules so runtime does not pin ffmpeg/jack from full alsa-plugins.
          alsa-pulse-plugin = pkgs.runCommand "oronix-alsa-pulse" { } ''
            mkdir -p "$out/lib/alsa-lib"
            cp ${pkgs.alsa-plugins}/lib/alsa-lib/libasound_module_*_pulse.so "$out/lib/alsa-lib/"
          '';

          runtime = pkgs.buildEnv {
            name = "oronix-runtime";
            paths = with pkgs; [
              bashInteractive
              dbus
              xwayland
              xwayland-satellite
              fontconfig
              # Lightweight metric-compatible Office Latin fonts (~7 MiB total, zero extra runtime deps).
              carlito
              caladea
              liberation_ttf
              glibc.bin
              glibcLocales
              tzdata.out
              xdg-utils
              gsettings-desktop-schemas
              hicolor-icon-theme
              adwaita-icon-theme
              alsa-pulse-plugin
              nix-ld
              nix-ld-libraries
            ];
          };
        in
        {
          inherit runtime opengl-driver fonts-conf;
          default = runtime;
        }
      );
    };
}
