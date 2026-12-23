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
          hasTurnip = system == "aarch64-linux" && builtins.pathExists ./turnip/libvulkan_freedreno.so;

          # Patch the local glibc Turnip ICD against nixpkgs libraries (no C compilation).
          turnip = pkgs.stdenvNoCC.mkDerivation {
            pname = "turnip-oronix";
            version = "local";
            src = ./turnip;
            nativeBuildInputs = [ pkgs.autoPatchelfHook ];
            buildInputs = with pkgs; [
              zlib
              zstd
              libdrm
              wayland
              libxcb
              libx11
              libxshmfence
              stdenv.cc.cc.lib
            ];
            dontStrip = true;
            installPhase = ''
              runHook preInstall
              mkdir -p "$out/lib" "$out/share/vulkan/icd.d"
              cp libvulkan_freedreno.so "$out/lib/libvulkan_freedreno.so"
              cat > "$out/share/vulkan/icd.d/freedreno_icd.aarch64.json" <<EOF
              {"file_format_version":"1.0.0","ICD":{"library_path":"$out/lib/libvulkan_freedreno.so","api_version":"1.4.370"}}
              EOF
              : > "$out/share/vulkan/icd.d/.oronix-turnip"
              runHook postInstall
            '';
          };

          opengl-driver = pkgs.buildEnv {
            name = "oronix-opengl-driver";
            paths = lib.optionals hasTurnip [ (lib.hiPrio turnip) ] ++ [ (lib.lowPrio pkgs.mesa) ];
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
        // lib.optionalAttrs hasTurnip { inherit turnip; }
        // lib.optionalAttrs (system == "aarch64-linux") (
          let
            pkgsX86 = import nixpkgs { system = "x86_64-linux"; };

            # Native aarch64 libraries dlopen()'d by Box64's library-wrapping layer.
            # Baked into box64's DT_RUNPATH via patchelf (NEVER exported in LD_LIBRARY_PATH,
            # which would crash Alpine musl tools like /usr/bin/nix).
            box64A64Libs = pkgs.buildEnv {
              name = "oronix-box64-a64-libs";
              pathsToLink = [ "/lib" ];
              ignoreCollisions = true;
              paths = map lib.getLib (
                with pkgs;
                [
                  stdenv.cc.cc
                  zlib
                  zstd
                  xz
                  bzip2
                  expat
                  libffi
                  glib
                  dbus
                  systemdLibs
                  libusb1
                  libcap
                  # Graphics / Wayland / Vulkan / EGL / X11-compat
                  vulkan-loader
                  wayland
                  libxkbcommon
                  libdrm
                  libglvnd
                  mesa
                  libx11
                  libxcb
                  libxext
                  libxfixes
                  libxcursor
                  libxi
                  libxrandr
                  libxrender
                  libxinerama
                  libxcomposite
                  libxdamage
                  libxxf86vm
                  libxshmfence
                  libva
                  numactl
                  # Audio
                  libpulseaudio
                  alsa-lib
                  libvorbis
                  libogg
                  mpg123
                  # Fonts / Input / Crypto / Networking / Printing / OpenCL
                  freetype
                  fontconfig
                  sdl2-compat
                  sdl3
                  gnutls
                  openssl
                  libssh
                  krb5
                  cups
                  ocl-icd
                ]
              );
            };

            # Emulated x86_64 base C/C++ runtime libs for generic non-Nix x86_64 binaries.
            box64X64Libs = pkgs.buildEnv {
              name = "oronix-box64-x64-libs";
              pathsToLink = [ "/lib" ];
              ignoreCollisions = true;
              paths = [
                pkgsX86.stdenv.cc.cc.lib
                pkgsX86.zlib
              ];
            };

            # Patch cached upstream box64 RPATH (zero C compilation; /run/opengl-driver/lib first for Turnip).
            box64Patched = pkgs.runCommand "oronix-box64-${pkgs.box64.version}" {
              nativeBuildInputs = [ pkgs.patchelf ];
            } ''
              mkdir -p "$out/bin"
              cp "${pkgs.box64}/bin/box64" "$out/bin/box64"
              chmod 0755 "$out/bin/box64"
              patchelf --add-rpath "/run/opengl-driver/lib:${box64A64Libs}/lib" "$out/bin/box64"
            '';

            wineX64 = pkgsX86.wineWow64Packages.wayland;
            dxvk32 = pkgsX86.dxvk.dxvk32;
            dxvk64 = pkgsX86.dxvk.dxvk64;

            oronixBox64Script = pkgs.writeShellScriptBin "oronix-box64" ''
              set -eu

              BOX64_BIN="${box64Patched}/bin/box64"
              X64_LIB_DIR="${box64X64Libs}/lib"
              UTIL_BIN="${lib.getBin pkgs.util-linux}/bin"

              # Ensure lscpu is reachable without overriding user PATH precedence.
              case ":''${PATH:-}:" in
                *:"$UTIL_BIN":*) ;;
                *) export PATH="''${PATH:+$PATH:}$UTIL_BIN" ;;
              esac

              # NEVER export glibc Nix libs into LD_LIBRARY_PATH (breaks Alpine musl tools like /usr/bin/nix).
              # Native aarch64 wrapped libs are baked into $BOX64_BIN's DT_RUNPATH.
              case ":''${BOX64_LD_LIBRARY_PATH:-}:" in
                *:"$X64_LIB_DIR":*) ;;
                *) export BOX64_LD_LIBRARY_PATH="''${BOX64_LD_LIBRARY_PATH:+$BOX64_LD_LIBRARY_PATH:}$X64_LIB_DIR" ;;
              esac

              # Work around Android SELinux execheap (ptitSeb/box64#4711) by keeping glibc malloc off brk().
              export MALLOC_MMAP_THRESHOLD_="''${MALLOC_MMAP_THRESHOLD_:-0}"

              # Keep LD_PRELOAD intact so Zink/Kopper EGL stays hardware-accelerated on Turnip.
              export BOX64_LOG="''${BOX64_LOG:-0}"
              export BOX64_NOBANNER="''${BOX64_NOBANNER:-1}"
              # Emulate ffmpeg/gstreamer helper libs whose Box64 0.4.4 native wrappers lack newer glibc/API symbols.
              export BOX64_EMULATED_LIBS="''${BOX64_EMULATED_LIBS:-libmpg123.so.0:libgomp.so.1:libmvec.so.1:libOpenCL.so.1}"

              # Empirically verified safe Dynarec defaults on 39-bit VA ARM64 (Box64 0.4.4):
              # NEVER set BOX64_DYNAREC_FORWARD=512 (causes cold Wine startup timeouts; keep default 128).
              export BOX64_DYNACACHE="''${BOX64_DYNACACHE:-1}"
              export BOX64_DYNAREC_BIGBLOCK="''${BOX64_DYNAREC_BIGBLOCK:-1}"
              export BOX64_DYNAREC_STRONGMEM="''${BOX64_DYNAREC_STRONGMEM:-1}"
              export BOX64_DYNAREC_SAFEFLAGS="''${BOX64_DYNAREC_SAFEFLAGS:-1}"
              export BOX64_DYNAREC_CALLRET="''${BOX64_DYNAREC_CALLRET:-1}"

              # Route child x86_64 ELF execve() inside lkernel through this RPATH-patched wrapper.
              if [ -z "''${ORONIX_BINFMT_X86_64:-}" ]; then
                case "$0" in
                  /*) export ORONIX_BINFMT_X86_64="$0" ;;
                  */*)
                    _oronix_dir="$(CDPATH= cd -- "$(dirname -- "$0")" 2>/dev/null && pwd -P || true)"
                    case "$_oronix_dir" in
                      /) export ORONIX_BINFMT_X86_64="/$(basename -- "$0")" ;;
                      /*) export ORONIX_BINFMT_X86_64="$_oronix_dir/$(basename -- "$0")" ;;
                    esac
                    unset _oronix_dir
                    ;;
                  *)
                    _oronix_self="$(command -v -- "$0" 2>/dev/null || true)"
                    case "$_oronix_self" in
                      /*) export ORONIX_BINFMT_X86_64="$_oronix_self" ;;
                      */*)
                        _oronix_dir="$(CDPATH= cd -- "$(dirname -- "$_oronix_self")" 2>/dev/null && pwd -P || true)"
                        case "$_oronix_dir" in
                          /) export ORONIX_BINFMT_X86_64="/$(basename -- "$_oronix_self")" ;;
                          /*) export ORONIX_BINFMT_X86_64="$_oronix_dir/$(basename -- "$_oronix_self")" ;;
                        esac
                        unset _oronix_dir
                        ;;
                    esac
                    unset _oronix_self
                    ;;
                esac
              fi

              # Gamepad / SDL evdev compatibility under rootless Android (no udevd / libusb).
              export SDL_JOYSTICK_DISABLE_UDEV="''${SDL_JOYSTICK_DISABLE_UDEV:-1}"
              export SDL_HINT_HIDAPI_LIBUSB="''${SDL_HINT_HIDAPI_LIBUSB:-0}"

              # Fontconfig fallback when launched outside a login shell.
              if [ -z "''${FONTCONFIG_FILE:-}" ]; then
                if [ -n "''${HOME:-}" ] && [ -r "''${HOME:-/root}/.local/state/oronix/fonts.conf" ]; then
                  export FONTCONFIG_FILE="''${HOME:-/root}/.local/state/oronix/fonts.conf"
                elif [ -r /root/.local/state/oronix/fonts.conf ]; then
                  export FONTCONFIG_FILE=/root/.local/state/oronix/fonts.conf
                elif [ -r /etc/fonts/oronix-fonts.conf ]; then
                  export FONTCONFIG_FILE=/etc/fonts/oronix-fonts.conf
                fi
              fi

              exec "$BOX64_BIN" "$@"
            '';

            oronixDxvkSetupScript = pkgs.writeShellScriptBin "oronix-dxvk-setup" ''
              set -eu

              DXVK64_BIN="${dxvk64}/bin"
              DXVK32_BIN="${dxvk32}/bin"
              DXVK_VER="${dxvk64.version}"
              BOX64_WRAP="${oronixBox64Script}/bin/oronix-box64"
              WINE_BIN="${wineX64}/bin/wine"
              WINESERVER_BIN="${wineX64}/bin/wineserver"
              FLOCK_BIN="${lib.getBin pkgs.util-linux}/bin/flock"

              ACTION="''${1:-install}"
              PFX="''${2:-''${WINEPREFIX:-''${XDG_DATA_HOME:-''${HOME:-/root}/.local/share}/oronix-wine/default}}"
              DLLS="d3d8 d3d9 d3d10core d3d11 dxgi"

              detect_prefix_arch() {
                if [ -f "$PFX/system.reg" ] && grep -q '^#arch=win32' "$PFX/system.reg" 2>/dev/null; then
                  PREFIX_ARCH="win32"
                elif [ "''${WINEARCH:-}" = "win32" ]; then
                  PREFIX_ARCH="win32"
                else
                  PREFIX_ARCH="win64"
                fi
                export WINEARCH="$PREFIX_ARCH"
              }

              export WINEPREFIX="$PFX"
              detect_prefix_arch
              unset DISPLAY
              export WAYLAND_DISPLAY="''${WAYLAND_DISPLAY:-wayland-0}"
              export WINEDEBUG="-all"

              ensure_prefix() {
                if [ ! -d "$PFX/drive_c/windows/system32" ]; then
                  echo "oronix-dxvk-setup: initializing Wine prefix at $PFX ..."
                  mkdir -p "$PFX"
                  WINEDLLOVERRIDES="mscoree,mshtml=" "$BOX64_WRAP" "$WINE_BIN" wineboot --init 9>&-
                  "$BOX64_WRAP" "$WINESERVER_BIN" -w 9>&-
                fi
                detect_prefix_arch
              }

              apply_reg_batch() {
                _reg_name="$1"
                _reg_file="$PFX/drive_c/windows/temp/$_reg_name"
                _rc=0
                WINEDLLOVERRIDES="mscoree,mshtml=" "$BOX64_WRAP" "$WINE_BIN" regedit /S "C:\\windows\\temp\\$_reg_name" 9>&- || _rc=$?
                rm -f "$_reg_file"
                return "$_rc"
              }

              cleanup_staged_dlls() {
                for _d in $DLLS; do
                  rm -f "$PFX/drive_c/windows/system32/''${_d}.dll.oronix-tmp"
                  rm -f "$PFX/drive_c/windows/syswow64/''${_d}.dll.oronix-tmp"
                done
              }

              case "$ACTION" in
                status)
                  echo "WINEPREFIX: $PFX"
                  if [ -d "$PFX/drive_c/windows/system32" ]; then
                    echo "Prefix: initialized ($PREFIX_ARCH)"
                  else
                    echo "Prefix: not initialized yet"
                  fi
                  vk_icd="''${VK_DRIVER_FILES:-''${VK_ICD_FILENAMES:-}}"
                  if [ -n "$vk_icd" ]; then
                    echo "Vulkan ICD: $vk_icd"
                  else
                    echo "Vulkan ICD: (not set)"
                  fi
                  installed64=0
                  installed32=0
                  total=0
                  for dll in $DLLS; do
                    total=$((total + 1))
                    if [ "$PREFIX_ARCH" = "win32" ]; then
                      if [ -f "$PFX/drive_c/windows/system32/''${dll}.dll" ] && cmp -s "$DXVK32_BIN/''${dll}.dll" "$PFX/drive_c/windows/system32/''${dll}.dll" 2>/dev/null; then
                        installed32=$((installed32 + 1))
                      fi
                    else
                      if [ -f "$PFX/drive_c/windows/system32/''${dll}.dll" ] && cmp -s "$DXVK64_BIN/''${dll}.dll" "$PFX/drive_c/windows/system32/''${dll}.dll" 2>/dev/null; then
                        installed64=$((installed64 + 1))
                      fi
                      if [ -f "$PFX/drive_c/windows/syswow64/''${dll}.dll" ] && cmp -s "$DXVK32_BIN/''${dll}.dll" "$PFX/drive_c/windows/syswow64/''${dll}.dll" 2>/dev/null; then
                        installed32=$((installed32 + 1))
                      fi
                    fi
                  done
                  if [ "$PREFIX_ARCH" = "win32" ]; then
                    echo "DXVK $DXVK_VER DLLs: 32-bit $installed32/$total (win32 prefix)"
                  else
                    echo "DXVK $DXVK_VER DLLs: 64-bit $installed64/$total, 32-bit $installed32/$total"
                  fi
                  reg_hits=0
                  if [ -f "$PFX/user.reg" ]; then
                    _dll_sec="$(sed -n '/^\[Software\\\\Wine\\\\DllOverrides\]/,/^\[/{/^\[/d;p;}' "$PFX/user.reg" 2>/dev/null || true)"
                    for dll in $DLLS; do
                      if printf '%s\n' "$_dll_sec" | grep -Eq "^\"$dll\"=\"native,builtin\"[[:space:]]*$"; then
                        reg_hits=$((reg_hits + 1))
                      fi
                    done
                    unset _dll_sec
                  fi
                  echo "DXVK DllOverrides: $reg_hits/$total"
                  if [ "$PREFIX_ARCH" = "win32" ]; then
                    if [ "$installed32" -eq "$total" ] && [ "$reg_hits" -eq "$total" ]; then
                      echo "Mode: DXVK $DXVK_VER (Vulkan)"
                    else
                      echo "Mode: WineD3D (OpenGL / Zink)"
                    fi
                  else
                    if [ "$installed64" -eq "$total" ] && [ "$installed32" -eq "$total" ] && [ "$reg_hits" -eq "$total" ]; then
                      echo "Mode: DXVK $DXVK_VER (Vulkan)"
                    else
                      echo "Mode: WineD3D (OpenGL / Zink)"
                    fi
                  fi
                  ;;
                install)
                  mkdir -p "$PFX"
                  exec 9>"$PFX/.oronix-init.lock"
                  "$FLOCK_BIN" 9
                  ensure_prefix
                  if [ "$PREFIX_ARCH" = "win32" ]; then
                    mkdir -p "$PFX/drive_c/windows/system32"
                    for dll in $DLLS; do
                      if ! cp -f "$DXVK32_BIN/''${dll}.dll" "$PFX/drive_c/windows/system32/''${dll}.dll.oronix-tmp" \
                        || ! chmod 0644 "$PFX/drive_c/windows/system32/''${dll}.dll.oronix-tmp"; then
                        cleanup_staged_dlls
                        exec 9>&-
                        exit 1
                      fi
                    done
                    for dll in $DLLS; do
                      mv -f "$PFX/drive_c/windows/system32/''${dll}.dll.oronix-tmp" "$PFX/drive_c/windows/system32/''${dll}.dll"
                    done
                  else
                    mkdir -p "$PFX/drive_c/windows/system32" "$PFX/drive_c/windows/syswow64"
                    for dll in $DLLS; do
                      if ! cp -f "$DXVK64_BIN/''${dll}.dll" "$PFX/drive_c/windows/system32/''${dll}.dll.oronix-tmp" \
                        || ! chmod 0644 "$PFX/drive_c/windows/system32/''${dll}.dll.oronix-tmp" \
                        || ! cp -f "$DXVK32_BIN/''${dll}.dll" "$PFX/drive_c/windows/syswow64/''${dll}.dll.oronix-tmp" \
                        || ! chmod 0644 "$PFX/drive_c/windows/syswow64/''${dll}.dll.oronix-tmp"; then
                        cleanup_staged_dlls
                        exec 9>&-
                        exit 1
                      fi
                    done
                    for dll in $DLLS; do
                      mv -f "$PFX/drive_c/windows/system32/''${dll}.dll.oronix-tmp" "$PFX/drive_c/windows/system32/''${dll}.dll"
                      mv -f "$PFX/drive_c/windows/syswow64/''${dll}.dll.oronix-tmp" "$PFX/drive_c/windows/syswow64/''${dll}.dll"
                    done
                  fi
                  mkdir -p "$PFX/drive_c/windows/temp"
                  _reg_name="oronix-dxvk-install-$$.reg"
                  {
                    printf 'REGEDIT4\n\n'
                    printf '[HKEY_CURRENT_USER\\Software\\Wine\\Drivers]\n'
                    printf '"Graphics"="wayland"\n\n'
                    printf '[HKEY_CURRENT_USER\\Software\\Wine\\DllOverrides]\n'
                    for dll in $DLLS; do
                      printf '"%s"="native,builtin"\n' "$dll"
                    done
                  } > "$PFX/drive_c/windows/temp/$_reg_name"
                  if ! apply_reg_batch "$_reg_name"; then
                    exec 9>&-
                    exit 1
                  fi
                  "$BOX64_WRAP" "$WINESERVER_BIN" -w 9>&-
                  exec 9>&-
                  if [ "$PREFIX_ARCH" = "win32" ]; then
                    echo "DXVK $DXVK_VER installed (32-bit, win32 prefix) in $PFX"
                  else
                    echo "DXVK $DXVK_VER installed (64-bit + 32-bit) in $PFX"
                  fi
                  ;;
                uninstall)
                  mkdir -p "$PFX"
                  exec 9>"$PFX/.oronix-init.lock"
                  "$FLOCK_BIN" 9
                  ensure_prefix
                  for dll in $DLLS; do
                    rm -f "$PFX/drive_c/windows/system32/''${dll}.dll"
                    if [ "$PREFIX_ARCH" != "win32" ]; then
                      rm -f "$PFX/drive_c/windows/syswow64/''${dll}.dll"
                    fi
                  done
                  mkdir -p "$PFX/drive_c/windows/temp"
                  _reg_name="oronix-dxvk-uninstall-$$.reg"
                  {
                    printf 'REGEDIT4\n\n'
                    printf '[HKEY_CURRENT_USER\\Software\\Wine\\DllOverrides]\n'
                    for dll in $DLLS; do
                      printf '"%s"=-\n' "$dll"
                    done
                  } > "$PFX/drive_c/windows/temp/$_reg_name"
                  if ! apply_reg_batch "$_reg_name"; then
                    exec 9>&-
                    exit 1
                  fi
                  WINEDLLOVERRIDES="mscoree,mshtml=" "$BOX64_WRAP" "$WINE_BIN" wineboot -u 9>&-
                  "$BOX64_WRAP" "$WINESERVER_BIN" -w 9>&-
                  exec 9>&-
                  echo "DXVK $DXVK_VER removed (reverted to WineD3D) in $PFX"
                  ;;
                *)
                  echo "Usage: oronix-dxvk-setup [install|uninstall|status] [WINEPREFIX]" >&2
                  exit 2
                  ;;
              esac
            '';

            oronixWineScript = pkgs.writeShellScriptBin "oronix-wine" ''
              set -eu

              BOX64_WRAP="${oronixBox64Script}/bin/oronix-box64"
              WINE_BIN="${wineX64}/bin/wine"
              WINESERVER_BIN="${wineX64}/bin/wineserver"
              FLOCK_BIN="${lib.getBin pkgs.util-linux}/bin/flock"
              DXVK64_BIN="${dxvk64}/bin"
              DXVK32_BIN="${dxvk32}/bin"
              DLLS="d3d8 d3d9 d3d10core d3d11 dxgi"

              export WINEPREFIX="''${WINEPREFIX:-''${XDG_DATA_HOME:-''${HOME:-/root}/.local/share}/oronix-wine/default}"
              if [ -f "$WINEPREFIX/system.reg" ] && grep -q '^#arch=win32' "$WINEPREFIX/system.reg" 2>/dev/null; then
                export WINEARCH="win32"
              else
                export WINEARCH="''${WINEARCH:-win64}"
              fi

              # Force native Wayland driver (winewayland.drv); NEVER fall back to unaccelerated Xwayland.
              unset DISPLAY
              export WAYLAND_DISPLAY="''${WAYLAND_DISPLAY:-wayland-0}"
              export WINEDEBUG="''${WINEDEBUG:--all}"

              # Auto-bootstrap a fresh prefix on first run (flock-serialized, single batched regedit /S).
              _oronix_bootstrapped=0
              if [ ! -f "$WINEPREFIX/.oronix-initialized" ]; then
                mkdir -p "$WINEPREFIX"
                exec 9>"$WINEPREFIX/.oronix-init.lock"
                "$FLOCK_BIN" 9
                if [ ! -f "$WINEPREFIX/.oronix-initialized" ]; then
                  # Suppress blocking modal Mono/Gecko GUI installers during prefix creation.
                  if ! WINEDLLOVERRIDES="mscoree,mshtml=" "$BOX64_WRAP" "$WINE_BIN" wineboot --init 9>&-; then
                    echo "oronix-wine: wineboot --init failed for $WINEPREFIX" >&2
                    exec 9>&-
                    exit 1
                  fi
                  "$BOX64_WRAP" "$WINESERVER_BIN" -w 9>&-

                  if [ ! -d "$WINEPREFIX/drive_c/windows/system32" ]; then
                    echo "oronix-wine: prefix initialization incomplete (missing system32) in $WINEPREFIX" >&2
                    exec 9>&-
                    exit 1
                  fi

                  _is_win32=0
                  if [ -f "$WINEPREFIX/system.reg" ] && grep -q '^#arch=win32' "$WINEPREFIX/system.reg" 2>/dev/null; then
                    _is_win32=1
                  elif [ "$WINEARCH" = "win32" ]; then
                    _is_win32=1
                  fi

                  _want_dxvk=0
                  if [ "''${ORONIX_WINE_DXVK:-1}" != "0" ] && [ -n "''${VK_DRIVER_FILES:-''${VK_ICD_FILENAMES:-}}" ]; then
                    _want_dxvk=1
                  fi

                  if [ "$_want_dxvk" -eq 1 ]; then
                    if [ "$_is_win32" -eq 1 ]; then
                      mkdir -p "$WINEPREFIX/drive_c/windows/system32"
                      for dll in $DLLS; do
                        cp -f "$DXVK32_BIN/''${dll}.dll" "$WINEPREFIX/drive_c/windows/system32/''${dll}.dll.oronix-tmp"
                        chmod 0644 "$WINEPREFIX/drive_c/windows/system32/''${dll}.dll.oronix-tmp"
                      done
                      for dll in $DLLS; do
                        mv -f "$WINEPREFIX/drive_c/windows/system32/''${dll}.dll.oronix-tmp" "$WINEPREFIX/drive_c/windows/system32/''${dll}.dll"
                      done
                    else
                      mkdir -p "$WINEPREFIX/drive_c/windows/system32" "$WINEPREFIX/drive_c/windows/syswow64"
                      for dll in $DLLS; do
                        cp -f "$DXVK64_BIN/''${dll}.dll" "$WINEPREFIX/drive_c/windows/system32/''${dll}.dll.oronix-tmp"
                        chmod 0644 "$WINEPREFIX/drive_c/windows/system32/''${dll}.dll.oronix-tmp"
                        cp -f "$DXVK32_BIN/''${dll}.dll" "$WINEPREFIX/drive_c/windows/syswow64/''${dll}.dll.oronix-tmp"
                        chmod 0644 "$WINEPREFIX/drive_c/windows/syswow64/''${dll}.dll.oronix-tmp"
                      done
                      for dll in $DLLS; do
                        mv -f "$WINEPREFIX/drive_c/windows/system32/''${dll}.dll.oronix-tmp" "$WINEPREFIX/drive_c/windows/system32/''${dll}.dll"
                        mv -f "$WINEPREFIX/drive_c/windows/syswow64/''${dll}.dll.oronix-tmp" "$WINEPREFIX/drive_c/windows/syswow64/''${dll}.dll"
                      done
                    fi
                  fi

                  # Batch Graphics=wayland and (when enabled) DXVK DllOverrides into ONE regedit /S call.
                  mkdir -p "$WINEPREFIX/drive_c/windows/temp"
                  _reg_name="oronix-init-$$.reg"
                  _reg_file="$WINEPREFIX/drive_c/windows/temp/$_reg_name"
                  {
                    printf 'REGEDIT4\n\n'
                    printf '[HKEY_CURRENT_USER\\Software\\Wine\\Drivers]\n'
                    printf '"Graphics"="wayland"\n'
                    if [ "$_want_dxvk" -eq 1 ]; then
                      printf '\n[HKEY_CURRENT_USER\\Software\\Wine\\DllOverrides]\n'
                      for dll in $DLLS; do
                        printf '"%s"="native,builtin"\n' "$dll"
                      done
                    fi
                  } > "$_reg_file"
                  if ! WINEDLLOVERRIDES="mscoree,mshtml=" "$BOX64_WRAP" "$WINE_BIN" regedit /S "C:\\windows\\temp\\$_reg_name" 9>&-; then
                    rm -f "$_reg_file"
                    echo "oronix-wine: registry configuration failed for $WINEPREFIX" >&2
                    exec 9>&-
                    exit 1
                  fi
                  rm -f "$_reg_file"
                  "$BOX64_WRAP" "$WINESERVER_BIN" -w 9>&-
                  : > "$WINEPREFIX/.oronix-initialized"
                  _oronix_bootstrapped=1
                fi
                exec 9>&-
              fi

              # Default DXVK settings: quiet logs unless overridden; optional HUD via DXVK_HUD=fps,devinfo.
              export DXVK_LOG_LEVEL="''${DXVK_LOG_LEVEL:-none}"
              export DXVK_STATE_CACHE_PATH="''${DXVK_STATE_CACHE_PATH:-''${XDG_CACHE_HOME:-''${HOME:-/root}/.cache}/dxvk}"
              mkdir -p "$DXVK_STATE_CACHE_PATH" 2>/dev/null || true

              if [ "$_oronix_bootstrapped" -eq 1 ] && [ "$#" -eq 2 ] && [ "$1" = "wineboot" ] && [ "$2" = "--init" ]; then
                exit 0
              fi

              exec "$BOX64_WRAP" "$WINE_BIN" "$@"
            '';

            # Convenience wrapper aliases (box64, wine, winecfg, wineboot, wineserver, regedit, msiexec, winepath, wineconsole, notepad, winefile).
            wineAliases = pkgs.runCommand "oronix-wine-aliases" { } ''
              mkdir -p "$out/bin"
              ln -s "${oronixBox64Script}/bin/oronix-box64" "$out/bin/box64"
              ln -s "${oronixWineScript}/bin/oronix-wine" "$out/bin/wine"
              for tool in winecfg wineboot regedit msiexec winepath wineconsole notepad winefile; do
                printf '#!/bin/sh\nexec "%s" "%s" "$@"\n' "${oronixWineScript}/bin/oronix-wine" "$tool" > "$out/bin/$tool"
                chmod 0755 "$out/bin/$tool"
              done
              cat > "$out/bin/wineserver" <<'EOF'
              #!/bin/sh
              export WINEPREFIX="''${WINEPREFIX:-''${XDG_DATA_HOME:-''${HOME:-/root}/.local/share}/oronix-wine/default}"
              EOF
              printf 'exec "%s" "%s" "$@"\n' "${oronixBox64Script}/bin/oronix-box64" "${wineX64}/bin/wineserver" >> "$out/bin/wineserver"
              chmod 0755 "$out/bin/wineserver"
            '';

            box64-wine = pkgs.buildEnv {
              name = "oronix-box64-wine";
              paths = [
                oronixBox64Script
                oronixWineScript
                oronixDxvkSetupScript
                wineAliases
                (lib.getBin pkgs.util-linux)
              ];
              pathsToLink = [
                "/bin"
                "/share/applications"
              ];
            };
          in
          {
            inherit box64-wine;
          }
        )
      );
    };
}
