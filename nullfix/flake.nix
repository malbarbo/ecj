{
  description = "NullFix: the JDK that runs it and the tools of the checks";

  inputs.nixpkgs.url = "github:NixOS/nixpkgs/nixos-26.05";

  outputs =
    { nixpkgs, ... }:
    let
      system = "x86_64-linux";
      pkgs = nixpkgs.legacyPackages.${system};
    in
    {
      devShells.${system}.default = pkgs.mkShell {
        packages = [
          # run.sh compiles NullFix with its `javac` and runs it with its `java`.
          pkgs.jdk25
          # src/nullfix/cascade.py, and the checks of Python.
          pkgs.python3
          pkgs.ruff
          pkgs.ty
        ];
      };
    };
}
