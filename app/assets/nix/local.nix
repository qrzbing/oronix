# Per-instance declarative configuration for Oronix.
# Loaded automatically by /etc/oronix/flake/flake.nix via oronix-packages.lib.mkInstance.
# Save and tap "Apply Config" (or run "Update / Repair Graphical Base") to apply changes.
{ pkgs, lib, ... }:
{
  # Instance-wide environment variables (set a value to null to unset):
  # env = {
  #   EDITOR = "vim";
  #   GSK_RENDERER = "gl";
  #   NO_AT_BRIDGE = null;
  # };

  # Extra POSIX shell snippet sourced by login shells (/etc/profile):
  # shellInit = ''
  #   alias ll='ls -la'
  # '';

  # Desktop defaults (enabled out of the box):
  # desktop = {
  #   gsettingsBackend = "keyfile"; # Persists GTK/GNOME settings without dconf-service
  #   gtkA11y = "none";             # Silences GTK4 accessibility warnings
  #   disableAtSpi = true;
  # };

  # XDG user directories seeded on first run (never overwrites existing user-dirs.dirs):
  # xdg.userDirs = {
  #   enable = true;
  #   createDirs = true;
  #   documents = "$HOME/Documents";
  #   download = "$HOME/Downloads";
  # };

  # Extra Fontconfig XML rules appended inside <fontconfig>...</fontconfig>:
  # fonts.extraConfig = ''
  #   <alias>
  #     <family>monospace</family>
  #     <prefer><family>JetBrains Mono</family></prefer>
  #   </alias>
  # '';

  # Per-app runtime overrides (keyed by binary name like "firefox", or .desktop key).
  # Also applied when launching via `oronix-run <cmd>` from a terminal.
  # apps = {
  #   firefox = {
  #     env = {
  #       MOZ_USE_XINPUT2 = "1";
  #       GSK_RENDERER = null;
  #     };
  #     extraArgs = [ "--new-instance" ];
  #     workDir = "/home/user/Projects";
  #     preExec = ''
  #       mkdir -p "$HOME/Downloads"
  #     '';
  #   };
  # };

  # Extra packages pinned into the instance runtime (must be available in binary cache):
  # runtime.extraPackages = with pkgs; [
  #   ripgrep
  # ];
}
