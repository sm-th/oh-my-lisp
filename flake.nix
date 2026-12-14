{
  description = "OML - object memory layer for agents, in babashka";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";

  outputs = { self, nixpkgs }:
    let
      systems = [ "x86_64-linux" "aarch64-linux" "x86_64-darwin" "aarch64-darwin" ];
      forAllSystems = f: nixpkgs.lib.genAttrs systems (system: f nixpkgs.legacyPackages.${system});
    in
    {
      devShells = forAllSystems (pkgs:
        let
          # Babashka runs OML; Git keeps the history of a store.
          shell = pkgs.mkShell { packages = [ pkgs.babashka pkgs.git ]; };
        in
        {
          default = shell;
          # What CI runs `bb test` in.
          ci = shell;
        });
    };
}
