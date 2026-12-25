{
  description = "Oronix per-instance Nix GUI runtime and configuration";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    oronix-packages = {
      url = "github:qrzbing/oronix-packages";
      inputs.nixpkgs.follows = "nixpkgs";
    };
  };

  outputs =
    { nixpkgs, oronix-packages, ... }:
    oronix-packages.lib.mkInstance {
      inherit nixpkgs;
      modules = [
        (if builtins.pathExists ./local.nix then ./local.nix else { })
      ];
    };
}
