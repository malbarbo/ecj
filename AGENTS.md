# AGENTS.md

This repository is a fork of Eclipse JDT Core. The code, the style and the contribution
rules of the upstream project come first in every file that comes from it. This file holds
the rules of the fork, and of `nullfix/`, which is the fork's own. It is for the branch
`nulls` only: it and `nullfix/` never go into a branch for the upstream.

## The fork

- `org.eclipse.jdt.core.compiler.batch/` is the batch compiler, with the fork's edits.
  Nothing else that comes from upstream is changed.
- `nullfix/` is the tool that infers which declarations can hold `null`, and `nullfix/map/`
  is its result for the current source. [`nullfix/README.md`](nullfix/README.md) explains
  both.

An edit to the compiler is one of two kinds:

- It makes the order of an output independent of the identity hash, so that the same source
  gives the same output in every run. Such an edit adds and removes no line.
- It removes a null that the batch compiler never uses: a test that cannot fire, a field
  that the constructor could write, a placeholder that no reader sees.

The behavior stays the same on every path that the batch compiler has: the same results,
exceptions, order of evaluation and side effects. Any other fix goes to the upstream
project. The one exception so far is the commit "treat TheNotFoundType as an unresolved
type"; another one is the user's decision.

A null edit counts only when the tool recognizes it. Run `nullfix/run.sh --map`, put the new
`nullfix/map/` in the same commit, and read its diff: positions leave the map, and none
enters without a reason that the commit message gives. Each edit has a comment with the ID
of its wave, such as `// NARROW-7`. The comments that say `ecj upstream-patches 000N
(bugs/<slug>)` mark the five edits that came first; the commit that made each one explains
it.

## Build and test

The upstream's build is Maven and is described in its README. For `nullfix/`, every command
runs in the shell of its flake:

```sh
cd nullfix
nix develop
./run.sh --map                  # both modes, about two minutes
./run.sh <label> 60 all         # one run, into results/<label>/, which git ignores
ruff format . && ruff check . && ty check src
```

Two runs over the same source give the same map, byte for byte.

## Commits

The subject is `<wave ID>: <what the edit does>`, or `nullfix:` / `docs:` outside a wave, in
the imperative mood and in under 65 characters. The body says why the behavior stays the
same. The repository is public, so a message or a comment does not name a private project, a
path of a machine or a document that a reader cannot open. No trailers.

The branch only moves forward: other projects pin its commits. Never rebase it, never
force-push it, and never use "Sync fork" on GitHub, which merges the tip of upstream's
`master`. A new upstream release enters by a merge of its tag. Push by name, after the
maintainer's scan of the new commits, and never with `--all`, `--mirror` or `--tags`:

```sh
git push origin nulls:refs/heads/nulls
```

## Language

English, in the code, the comments, the messages and the docs.
