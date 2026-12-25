{
  description = "Official minimal Niri-inspired horizontal scrolling external WM for Oronix";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs = { self, nixpkgs }:
    let
      systems = [ "aarch64-linux" "x86_64-linux" ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f nixpkgs.legacyPackages.${system});
    in
    {
      packages = forAllSystems (pkgs:
        let
          pkg = pkgs.stdenv.mkDerivation {
            pname = "oronix-wm-niri";
            version = "0.1.0";
            src = ./.;

            makeFlags = [ "CC=${pkgs.stdenv.cc.targetPrefix}cc" ];

            doCheck = true;
            checkTarget = "test";

            installPhase = ''
              runHook preInstall
              make install PREFIX="$out"
              runHook postInstall
            '';

            meta = with pkgs.lib; {
              description = "Minimal Niri-inspired horizontal scrolling desktop WM for Oronix (oronix-wm-v1)";
              license = licenses.mit;
              platforms = systems;
              mainProgram = "oronix-wm-niri";
            };
          };
        in
        {
          default = pkg;
          oronix-wm-niri = pkg;
        }
      );
    };
}
