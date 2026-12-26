# AGENTS.md

Guidance for working in this repository.

## Project

compose-rust lets Rust code author declarative UI with **Dioxus** (`dioxus-core` VirtualDom, `rsx!`, hooks). An **AOT-compiled Compose Multiplatform** renderer draws the UI and handles text and IME.

- `compose-rust/`: Rust side (Host). Dioxus renderer crate, boundary shims, codegen.
- `renderer/`: Kotlin side (Renderer). Amper project. The schema interpreter
  lives in `desktop/src/renderer/`; `ios/src/shared/` symlinks the same files so there is one
  copy. `shared/` is the JVM development shell only, not the renderer.
- The design systems and the Liquid Glass material live in the Compose fork,
  `thisisthepy/compose-multiplatform-core-extended`, under `extended/design-systems/`. They
  must never depend on the renderer, so they can be published alone. The token test reads
  them at the commit `renderer/scripts/build-compose.sh` pins, fetched into `.scratch/` by
  `scripts/fetch-design-systems.sh`.
- `docs/INTENT.md`: why the project exists, decisions (D1–D9), rejected alternatives.
- `docs/SPEC.md`: requirements (`FR-*`, `NFR-*`, `PR-*`) with acceptance criteria.
- `PROJECT.md`: scope, milestones (M0–M7), open questions.

## Spec Driven Development

1. **SPEC is the source of truth.** Before implementing a behavior, find its SPEC ID. If none exists, stop and ask for one rather than writing the behaviour and a requirement for it in the same breath (2). Once it is agreed, it lands in its own commit, before the code.
2. **Never edit `docs/SPEC.md`, `docs/INTENT.md` or `PROJECT.md` without being asked to.**
   Not a requirement, not an acceptance criterion, not a decision, not a status. Propose
   the change, say what it costs and what it buys, and wait. This holds even when the
   change looks like a correction, and it holds hardest when the code cannot do what the
   document says: the requirement is not the thing that gives way.

   This is written down because it happened. FR-19.2 says a bar's content sits on the same
   line as the window buttons. The code left a measured 15 pixel step, the way to fix it
   looked unreachable, and the rule was rewritten to describe what the code already did.
   The reachability was wrong as well, so the rewrite traded a real requirement for a
   false reason. A requirement that moves whenever the code cannot meet it records nothing.

   Fixing an ID that points at a renamed test, or a link that has rotted, is not this.
   Changing what the project promises is.
3. If code and SPEC disagree, fix the code. If the SPEC is wrong, say so and ask; do not
   edit it and carry on.
4. Decision changes go to `docs/INTENT.md` first, then SPEC, then code, and the decision
   itself is the owner's to make (2).
5. When a requirement's acceptance criteria are verified, update its status (`Draft` → `Agreed` → `Done`) in the same change that proves it. A status is a statement about evidence, so this one follows the evidence rather than needing to be asked for; every other edit to those documents does.
6. Resolved open questions are removed from `PROJECT.md` and recorded as decisions in INTENT/SPEC, once the question has actually been answered by the person who asked it.

## No legacy or interim code

Owner, 2026-11-29: "레거시 코드들 임시로 남겨둔것들 있던데 왜 일을 그딴식으로 하는거야? 이번에 정상적으로
바로잡도록 하고, 그딴식으로 작업하게 허용한 규정 메모리 문서 전부 리바이즈 진행해".

1. **Nothing temporary merges.** No legacy, interim, transitional, compatibility or parallel code
   path, no "kept for now", no "removed in a later PR". A migration deletes the old path in the
   same PR that adds the new one.
2. **Toolkit bugs are fixed in the toolkit.** A bug in compose-rust, dioxus-compose or
   compose-multiplatform-core-extended gets an issue there and is fixed there first. No workaround
   for it merges in the code that uses the toolkit; that PR waits for the fix or lands with the new
   pin. When a fix ships, the code that waited is cleaned in the next PR and checked on a display
   then, never "kept until checked".
3. **No stand-ins for a missing part.** A screen or client whose server side is missing gets the
   server side built (SPEC first), not a local or demo stand-in in production code.
4. **Old data formats** are migrated once, on read, by a tested migration that has a removal
   date in the SPEC; no field is kept only "for backwards compatibility".
5. Plans and reviews reject any step that schedules a leftover. An existing marker of this kind
   (`TODO(server)`, `TODO(<toolkit>#N)`, "workaround kept until", "legacy", "transitional") is a
   bug to fix, not a convention to copy.

## Branches

`develop` is where work happens. `release` and `main` are produced from it by
`.github/scripts/release/sync-release.sh`, which strips `PROJECT.md`, `AGENTS.md`, `CLAUDE.md`, everything directly
under `docs/`, and the whole `experiments/` folder. A file on `main` must therefore never depend on
something under `experiments/`; a comment may name it only as being on `develop`.

1. **Publishing is one way: develop to release to main.** Never merge `release` or `main`
   back into `develop`. Their history contains the deletion of the planning documents, and
   merging it replays that deletion as if someone intended it.
2. **Start every branch and worktree from `develop`.** A worktree created from the default
   branch starts on `main`, which has neither the planning documents nor the recent work.
   Check with `git log --oneline -1` and `git reset --hard origin/develop` before touching
   anything. Merging `develop` in afterwards is not equivalent: the merge carries main's
   deletions with it.
3. `scripts/tests/planning-docs.test.sh` fails if those documents go missing, so the loss
   is caught rather than discovered weeks later.
4. **Every worktree builds into its own `target/`.** Two checkouts sharing one build
   directory run each other's binaries. Cargo leaves the package path out of the unit hash
   for a path package, so identical sources in two places are a single cache entry, and
   everything fixed at compile time (`env!("CARGO_MANIFEST_DIR")`, `include_str!`, what a
   build script left in `OUT_DIR`, the renderer's install name) comes from whichever
   checkout compiled first. A `cargo run --bin codegen` in the main checkout generated
   into an agent's worktree that way, and a sample built there came up with a black
   window. Run `scripts/setup-worktrees.sh --all` after adding a worktree, and never set
   `target-dir` or `CARGO_TARGET_DIR` anywhere that outlives a single command.
5. **Prune worktrees you are not using.** A worktree costs about 1GB once it is built
   and tested, and about 2GB once `scripts/check.sh` has run benchmarks in it. Ten of them filled a 349GB volume to 100% and took down every build then
   running, which is what sharing one build directory was trying to avoid.
   `scripts/setup-worktrees.sh` prints what each one costs and how much room is left.
6. **Start a background agent with `scripts/launch-agent.sh`.** It creates the worktree
   from `origin/develop` and gives it its own build directory.
7. **One worktree per agent, and never two workers in the same checkout.** Switching
   branches changes every file under that checkout, so a `git checkout` while an agent is
   working pulls the files out from under it. Work has been lost that way. Give a
   background agent its own worktree and leave that checkout alone until it finishes.
8. **Work branches are named `feat/<topic>`.**
9. **Merge with `gh pr merge --delete-branch`**, then remove the local branch and its
   worktree.
10. **Only `main`, `develop` and `release` stay on the remote.** A branch merged into
    `develop` is deleted; its commits are in `develop`, so nothing is kept for it, no
    `archive/` tag either. In the forks, `extended` and the upstream branch (`jb-main`) stay, and a branch merged
    into `extended` is deleted the same way.
    **A branch lives until its work is done, and is deleted in the same step** (owner,
    2026-12-14, after finding 148 branches in the Ember repository: "합쳐지면 바로 바로
    지우라고 했지?"; same rule as thisisthepy's repositories). Only `main`, `develop` and
    `release` are standing branches.
    - Merge with `gh pr merge --delete-branch`. In the same step remove the local branch, its
      worktree and every build output made for it (its `target/`, `build/`, scratch folder).
      Work is not finished while any of these remain.
    - A pull request closed without merging: its branch is deleted when it is closed, with the
      reason in a closing comment (superseded by #N, landed through #N, decided against).
    - A CI, train or probe branch, here or on a fork used only to run CI, is deleted as soon as
      its run has been read.
    - No archive tags for deleted branches. A closed pull request keeps its commits on GitHub.
    **No work branch is left behind** (owner, 2026-12-14: "담당이 바뀌거나 사용 상한으로
    멈추면서 중간에 손을 놓은 경우는 발생해서는 안되는거야"). Every pushed work branch has an
    open pull request (a draft while unfinished) that says what is done and what is left. When a
    worker stops, runs out of budget or hands the work to someone else, the pull request is updated
    with that state and the next owner named, in the same step. Splitting work into several
    branches that are then folded into one is not done; when it happens, the folded branches are
    deleted when the combined pull request opens. A branch older than a day with no pull request
    is a finding the leader's hourly check fixes: landed, given its pull request, or deleted.
11. **Outside repositories need the owner's approval.** No issue, comment, pull request or
    fork on a repository outside the DarkPyonix, thisisthepy and LogitAI organizations (for
    example DioxusLabs/blitz) without the owner's explicit approval, asked through the leader
    first. An upstream bug stays as our own issue, patch and SPEC note until the owner approves
    posting (owner, 2026-12-12).
12. **Keep external libraries on their latest release, and drop patches they make unneeded.**
    An upstream fix stays as our own local patch. Every external library moves to its latest
    release, and each upgrade re-tests every patch against it and deletes, in the same pull
    request, each one the new release makes unneeded. A patch outliving its reason hides what
    upstream already fixed and makes the next upgrade harder (owner, 2026-12-12).

### Releasing

A new version is what reaches `main`, so a release goes through `main` and nowhere else.

1. **Bump the version on `develop`.** A pull request sets the crate version in
   `compose-rust/Cargo.toml` and `Cargo.lock` and turns `## Unreleased` in `CHANGELOG.md`
   into the version's heading. It merges like any other pull request.
2. **Release sync carries it to `main`.** The push to `develop` runs
   `.github/workflows/release-sync.yml`, which rebuilds `release` and opens or updates the
   pull request from `release` into `main`. Every check on that pull request has to pass.
3. **The merge into `main` is the owner's.** An agent never merges `release` into `main`;
   it reports that the pull request is green and stops.
4. **The tag goes on `main`'s merge commit, never on `develop`.** Once the owner has merged,
   tag that merge commit `v<version>` and push the tag. The tag runs the Native renderer
   test, which attaches the renderers to the GitHub release, and its success starts
   Publish to crates.io. The tag is the release: a tag on `develop` would publish a commit
   that never reached `main`.
   The one exception is the `renderer-dev` tag, which holds development renderer assets
   (owner, 2026-10-25). CI only uploads assets to its release, and the schema-renderer
   pruning (SPEC 5.3.8) may delete that release's old assets; it never touches another
   release, never moves that tag and never creates another.
5. Never delete or move a published tag or release. A crates.io version can be yanked but
   never replaced, so a broken release is fixed by the next version.

## Issues

Owner, 2026-12-26, after finding 182 open issues, dozens of them already landed: "왜 자꾸 이슈
관리가 똑바로 안되는거야? 너의 규정에 문제가 있는거같은데". `develop` is not the default branch, so
GitHub never closes an issue when a pull request merges into it.

1. **An issue is closed in the step that merges its work.** Whoever merges runs
   `gh issue close <N> --comment "Landed via #<PR>"` for every issue the pull request closes. The
   merge is not finished while one of them is open.
2. **`Closes` means every criterion is met.** Write the keyword before each number
   (`Closes #1, closes #2`). A pull request that does part of an issue says `Refs #<N>`, and the
   merge step comments on the issue with what is left.
3. **An issue that waits only for a check** (a display, a device, the owner) says so in its last
   comment, with who checks and how.
4. **One issue per outcome.** Search open and closed issues first. The same work on several
   platforms or harnesses is one issue with a checklist.
5. **The leader's hourly check counts issues too**: open issues, and open issues whose pull
   request has merged. The second number is brought to zero each time: closed, or commented with
   what is left.

## CI naming

Workflow files and names, in `.github/workflows/`:

- `test.yml`, "Test": the basic checks.
- `release-sync.yml`, "Release sync": develop to main sync; its script is `.github/scripts/release/sync-release.sh`.
- `publish-crates.yml`, "Publish to crates.io": the tag release, started by `workflow_run` once the renderer workflow has succeeded, or by hand with `workflow_dispatch` and an existing `v*` tag to re-run a failed publish.
- `pages.yml`, "Pages": docs.
- `test-<target>.yml`, "<Target> test": reusable special checks for one target.

**Development CI runs only by explicit dispatch, one run at a time** (owner, 2026-11-14).
Only the leader dispatches `ci.yml` on the latest ref; teammates ask the leader. Batch suites
and changes into one run. The `dev-ci` group lets a running run finish and replaces a queued
run with the newest dispatch. Release tags, publishing, release-sync and Pages keep their triggers.

Job names are English sentence case and say briefly what the job does. Matrix jobs read "<what> (<os>, <version>)". The same role keeps the same name across repos.

## Where files go

1. **Everything this project makes stays inside this repository.** Worktrees, experiments,
   probes, scratch files, build outputs, and anything downloaded to build or test with.
   Not `/tmp`, not a directory beside this checkout, not the home directory. The owner has
   to be able to find all of it in one place and remove it by removing one place, and has
   never agreed to anything being written anywhere else.
2. Where inside:
   - worktrees: `.claude/worktrees/<name>/` (ignored by git);
   - throwaway work, probes and downloads: `.scratch/<name>/` (ignored by git);
   - experiments worth keeping: `experiments/<name>/`, committed (on `develop` only; it is not published to `main`);
   - build outputs: `target/` and `build/`, where the tools already put them.
3. A change to Compose or skiko goes to `thisisthepy/compose-multiplatform-core-extended`
   (branch `extended`) as a commit. This repository uses a pinned commit of that fork
   (`renderer/scripts/build-compose.sh`,
   `renderer/scripts/compose-fork.changes`) and builds it inside `.scratch/`.
   No Compose or skiko change lives in this repository.
   **Every change to desktop window code goes to the fork as well** (owner, 2026-10-17;
   INTENT D19): window, input, IME, menus, chrome, resize, accessibility and the window's
   C/Obj-C layer, for both the GraalVM and the Kotlin/Native path, on every OS. Fix it in
   `extended`, then move the pin here. This repository keeps only the renderer's glue to a
   window (the calls it makes and the symbols it links). A window fix made here first, even
   as a stopgap, is not allowed: it is how Windows and GraalVM window code ended up living
   only in this repository's branches.
4. Caches a toolchain keeps for itself (`~/.cargo`, `~/.rustup`, `~/.gradle`, `~/.m2`,
   `~/.konan`, cargo-xwin's cache) belong to the tool and stay where it puts them.
   Downloading or installing a tool this project does not already use is not a cache: ask
   first, and put it inside `.scratch/`.
5. If a task seems to need a path outside the repository, ask before writing there. Being
   asked and told yes is the only exception, and it covers that path for that task.

This is written down because it happened. Probes and their builds went to `/tmp`, a Wine
download went to `/tmp`, and worktrees went to `../agent-runs`, and the owner had agreed to
none of it.

## Repository root

1. **Nothing new goes in the root without the owner's approval.** Not a folder, not a
   file. Propose it first: what it is, why it is needed, and why no existing directory
   can hold it. Then wait for the answer.
2. The approved root entries are:
   - folders: `.github/`, `compose-rust/`, `docs/`, `experiments/`,
     `renderer/`, `samples/`, `scripts/`;
   - files: `.gitignore`, `Cargo.toml`, `Cargo.lock`, `CHANGELOG.md`, `LICENSE`,
     `README.md`, `AGENTS.md`, `PROJECT.md`;
   - temporary, each with the date it leaves:
   `adapters/` and `bench/dioxus-baseline/` moved to dioxus-compose on 2026-10-04 (#37
   step 4); `design-systems/` moved to compose-multiplatform-core-extended (#39).
   `scripts/bench/` holds the pin of the Dioxus baseline FR-39 compares against
   (`scripts/bench/fr39-baseline.env`).

   Ignored local directories (`.claude/`, `.scratch/`, `target/`, `build/`) are not part
   of the tree and are covered by "Where files go" above.
3. A crate, benchmark or tool that needs a home goes inside the folder it belongs to
   (`compose-rust/macros/`, `compose-rust/benches/<name>/`, `renderer/desktop/<name>/`), not beside it.
4. Scripts that only CI runs live in `.github/scripts/`. `scripts/tests/` is the one test
   folder outside the crates.

This is written down because it happened. One-off scripts, a stray build directory and
a container definition each became a root folder, and the root stopped telling a reader
what the project is made of.

## Background agents

These bind the agent and whoever dispatches it equally. Both have been broken by the
person writing the task prompt, not by the agent reading it, so
`scripts/tests/agent-launchers.test.sh` checks that all three launchers state them and
the launchers inject them ahead of whatever the prompt says.

1. **A background agent never builds the renderer.** Not `./kotlin build`, not
   `./kotlin test`, not Amper, Gradle, dx or native-image, and nothing under
   `renderer/*/scripts/`. Those builds reach outside the worktree into
   caches every checkout on the machine shares (`~/.m2`, `~/.cache/JetBrains/Kotlin`,
   Gradle's), they cost tens of minutes each, and six agents were once told to run them
   and did, at the same time, which took the machine down.

   **Do not write a build command into a task prompt.** That is how it happened: the
   ban was spoken and never written down, so the next prompt asked for exactly the
   thing the ban forbade.

   An agent writes the Kotlin and writes its tests without watching them go green.
   Whoever merges the branch runs the renderer build and the Kotlin tests. That is a
   real cost and it is the deal: the Kotlin side is verified at the merge, not in the
   worktree. **Cargo is a build too: an agent runs no `cargo build`, `test`, `check`,
   `clippy` or `run`.** Rust builds alone have overloaded this machine (load 120 to 160)
   with several agents compiling at once. The owner's words: "서브 에이전트 알바들한테는
   러스트 빌드 시키지 마라고. 규정에도 추가시켜".

   **The one exception is a single temporary builder sub-agent, and the session does not
   build either.** The owner, 2026-10-03: "빌드 작업 니가 직접 하지 말고 서브 에이전트 하나
   임시로 만들어서 개한테 시켜야지", "니가 작업 붙잡고 있으면 다른 일들도 진행이 안되잖아".
   A session that holds a build holds up every other piece of work it is running, so it
   does not run builds or tests itself. It starts one builder for them with `--builder`
   (or `DXC_AGENT_BUILDER=1`) on any of the three launchers, and only one at a time. The
   builder builds and tests one command at a time with `CARGO_BUILD_JOBS=2`, in its own
   worktree and its own `target/`, never with a shared `CARGO_TARGET_DIR`, and edits no
   code beyond the minimal fixes a build needs, which it reports with the commands it ran
   and their output. Coding, research and documentation agents still build nothing. When
   no builder is needed, push and let CI build.

2. **A background agent never decides that part of its task is out of scope.** If the
   task says implement it, it gets implemented. No narrowing, no deferring, no "future
   work", no "1.1", no TODO standing in for the feature, and above all no writing that
   judgement into SPEC or INTENT as though it were settled. A whole section of the SPEC
   had to be withdrawn because exclusions accumulated that nobody had asked for.

   Disagreeing is allowed and wanted. Deliver everything else in full, then say in the
   final report what was not done and why. The failure is the silence, not the
   disagreement: a gap nobody mentions is found later by someone who assumed it was
   there.

   **The final report is not a licence.** Saying what was skipped does not discharge the
   obligation to do it. That clause is for work that turned out to be impossible or
   blocked, not for work judged not worth doing, and the difference is whether anything
   stopped you. "Nobody asked for it" and "the task did not name it" are not blockers.

   **Nothing that the thing cannot work without is out of scope.** The deliverable is the
   working whole, not the part the task happened to name. A platform whose renderer
   compiles into a library that nothing can link is not delivered; the build that produces
   it and the path that links it are part of it, named or not. The test is whether someone
   can use what you built without writing the missing piece themselves.

   This is written down because it happened, and because the rule above was already here
   when it did. A Linux window was built, and its report said a build script and the
   host-side link were "outside the task's stated scope" because writing them "seemed
   worse than naming it". They were the difference between a renderer and a directory of
   source files. The report was honest and the work was unfinished, and those are not
   alternatives.

3. **Whoever reads the report is bound by the same rule.** An "out of scope" in a report
   is not an answer to be relayed onward; it is a thing to send back. Passing it up as
   though the question were settled makes the reader the second person to decide it,
   which is exactly what rule 2 forbids the first from doing. The same incident above
   travelled a whole message further because it was repeated rather than caught.

## Writing

The house style is `docs/style/writing.md` in `thisisthepy/pythonx-compose`, on its
`develop` branch
([source](https://github.com/thisisthepy/pythonx-compose/blob/develop/docs/style/writing.md)).
It is the standard for every document here, and it applies whenever a doc is edited:
README files, the guide, the planning documents, doc comments. The owner set one style for
the thisisthepy and darkpyonix projects, so a reader moving between them meets the same
voice. In short:

- Present tense for what is true now. What is not done carries its status and the issue
  that tracks it, so a plan never reads as shipped.
- Short, plain sentences, one idea each. A rule or a limitation comes with its reason.
- English and Korean say the same things in the same order, written naturally in each
  language rather than translated word for word.
- Korean user docs (README, the guide) use 합니다체; internal docs use 한다체.
- Code, commands, file names and identifiers keep their original spelling, in code format.

Apply it to the lines you write or change. A whole-document rewrite is its own task, not a
side effect of an unrelated edit. The rules below come on top of it.

1. **Never use em dashes.** Not in docs, code comments, commit messages, pull request text or UI copy. Use a comma, a colon, parentheses, or start a new sentence. Hyphens in compound words and en dashes in numeric ranges are fine.
2. Language: `README.md` and the guide site (`docs/guide/`) are English, with translations under `docs/locales/` and `docs/guide/ko/`. The internal planning documents (`PROJECT.md`, `docs/INTENT.md`, `docs/SPEC.md`) are Korean. Code, code comments, scripts and this file are English.
3. **Never cite SPEC or INTENT from code.** No `(SPEC PR-4)`, no `NFR-8 needs this`, no
   `INTENT D9-macOS`, in comments, error messages, log lines or assertion text. Those
   documents are stripped from the published branch, so a citation points at nothing for
   most readers, and it goes stale the moment a requirement is renumbered. Worse, it reads
   as an explanation while explaining nothing: a reader who hits the error still does not
   know what went wrong.

   Say the actual reason instead. `"the protocol encodes strings as UTF-8 (SPEC PR-4)"`
   becomes `"this codec only encodes UTF-8; $name was requested"`. If the reason needs a
   paragraph, write the paragraph. The test is whether someone with no access to the
   planning documents can act on what you wrote.

   Two exceptions, both deliberate: **commit messages and pull request text** may reference
   requirement IDs, because they are addressed to people working in this repository, and
   **test names** (`fr4_set_prop_does_not_recompose_siblings`) keep theirs, because the
   traceability from a failing test to its requirement is the point of the TDD rules below.
   Anything a test *prints* follows the rule above.
4. **Python-side tooling in examples is uv, ppp (pypackpack) and tcl (toolchain-lite) only.**
   Never `pip install`, `python -m pip` or a bare `python3 script.py`: run a script with
   `uv run`, add a package with `uv add`, `ppp` or `tcl`. Rust examples stay `cargo`. The
   reason is one toolchain story across the thisisthepy and darkpyonix projects: a reader
   who set up uv for one of them can run every example in all of them, and a single pip
   line sends them down a second setup. `scripts/tests/no-pip-examples.test.sh` checks it.

## Test Driven Development

SDD says what to build; TDD is how it gets built. Tests come from SPEC acceptance criteria, so a requirement without a test is not done.

1. **Red, green, refactor.** Write the failing test first, make it pass with the simplest change, then clean up with the test still green.
2. **Name tests after the requirement**: `fr4_set_prop_does_not_recompose_siblings`, `pr2_batch_applies_atomically`. A reader should be able to go from a failing test to the SPEC line it defends.
3. **No production change without a test that would have caught its absence.** A bug fix starts with a test that reproduces the bug.
4. **Commit order**: the test and the code that makes it pass go in the same commit. What merges into `develop` (the pull request head) must pass CI; intermediate commits inside a pull request do not need to build on their own. Say in the commit body which SPEC criterion it covers.
5. **Test through the public surface**: the Rust crate's API and C exports; the Renderer's interpreter and `HostConnection`. Do not assert on internals that the SPEC does not describe.
6. **Fakes, not mocks of our own protocol.** Use `FakeHostConnection` and the mock renderer; assert against the checked-in protocol vectors so both sides stay in lockstep.
7. **Performance is a test too.** §5.1 budgets are benchmarks with recorded numbers, and the allocation ceiling is an assertion, not a note.

Not everything can be automated. IME behaviour (§6) and accessibility (§7) are manual checklists run on the native-image build, and visual results are confirmed by running the app. When a requirement can only be checked by hand, say so in the SPEC item instead of leaving it untested silently.

## Hard constraints (INTENT §2)

Never introduce anything that violates these. If a task seems to require it, stop and ask.

- **No UI built from a webview** (owner, 2026-11-27): the application's UI is drawn by Compose, never by WKWebView, WebView2, WebKitGTK, Tauri or wry. Web content the application did not build may sit inside a window as one `WebView` widget (SPEC FR-92), hosted by the fork's window modules and loaded only when the first one is created (NFR-2).
- **No bundled JVM**: desktop ships as one executable per application with an AWT-free renderer linked in (Kotlin/Native on macOS, Linux and Windows; INTENT D4, NFR-14, NFR-15). GraalVM native-image remains only where a platform has no Kotlin/Native renderer yet. iOS ships as Kotlin/Native. The JVM is allowed only for the development shell.
- **No hand-written JNI or cinterop glue**: all boundary shims are generated from the Rust schema (FR-7).
- **Type safety on the Rust side**: schema types are defined in Rust as the single source; Kotlin types are generated.
- **Compose-quality text and IME**: never add a code path that bypasses Compose's platform text input.

## Architecture rules

- **Boundary model (PR-1)**: synchronous, same-thread direct calls, like JSI.
  - The VirtualDom runs on the Renderer UI thread.
  - Do not add async queues or ring buffers between Host and Renderer.
  - The batch buffer is a call argument, not a queue.
- **Boundary surface (PR-2)**: only primitives, pointers, and lengths cross it.
  - Keep it to the `compose_rust_host_*` / `compose_rust_renderer_*` functions.
  - Adding an entry point requires a SPEC change.
- **Threads (PR-3)**: no domain work on the UI thread.
  - PTY, network, streaming, and I/O run on Host worker threads.
  - Workers update Dioxus signals; the Host requests a frame internally. User code never calls boundary functions.
- **Encoding (PR-4)**: fixed-layout, zero-copy records generated by codegen. No serde formats (postcard, bincode, JSON) on the hot path.
- **UI-local state lives in Kotlin (D5)**:
  - `TextField` is uncontrolled.
  - Never round-trip IME composition text through Rust.
  - Scroll position, focus, and animation state stay in the Renderer.
- **Stable Compose API only (NFR-6)**: if an `@InternalComposeUiApi` or experimental API is unavoidable, isolate it in a single adapter file and pin the version.
- **Naming (PR-7)**: follow each ecosystem's conventions.
  - Rust: Dioxus names (`launch`, `use_*`, `VirtualDom`).
  - Kotlin: Compose names (`ComposeRustContent`, `rememberComposeRustHost`, `requestFrame`).
  - Widgets reuse Compose names (`Column`, `LazyColumn`).
  - C symbols use the `compose_rust_` prefix.
- **Frame budget (NFR-9, SPEC §5.1)**: performance must be indistinguishable from hand-written Compose.
  - Target: ≤ 10% frame-time overhead vs. a pure-Compose baseline.
  - Zero steady-state heap allocation in the Host.
  - No extra frames of input latency.
  - Treat budget regressions as bugs.
- **Crash isolation (NFR-7)**: protocol errors produce a `ProtocolError` event, never a process abort.
- **Web (PR-6)**: Kotlin/Wasm owns the single `WebAssembly.Memory`; Rust imports it and both read the arena in place. Calls are direct wasm-to-wasm calls with no JavaScript on the path, in either direction (the owner's decision). Renderer to Host goes through a generated `call_indirect` trampoline module whose table the loader fills with the Host's exports once both modules exist (4.35 ns in Safari 26.5, 7.11 ns in Chrome 154); Host to Renderer binds a wasm import straight to a Kotlin export. Never put a JS forwarder, serialisation, a data copy, an async queue or a thread hop on a boundary call.

## Commits

- **One logical change per commit.** Split work by feature or requirement. Do not mix SPEC edits, refactors, and features in one commit.
- Subject format: `<Type>: <imperative summary>`
  - `Feat`: new functionality
  - `Fix`: bug fix
  - `Refactor`: behavior-preserving code change
  - `Docs`: README, PROJECT, INTENT, SPEC, AGENTS.md
  - `Test`: tests only
  - `Chore`: build, tooling, dependencies, config
- Reference SPEC IDs in the subject or body when relevant, e.g. `Feat: Return handler result from dispatch_event (PR-2)`.
- **Do not add `Co-Authored-By` trailers or any AI attribution** to commits or PR descriptions.
- Commit only when asked, or when a task explicitly includes committing. Never force-push or rewrite published history without permission.
- Do not commit `.DS_Store`, build outputs (`target/`, `build/`, `.gradle/`, `.kotlin/`), or native-image artifacts.

## Verification

- A milestone is complete only when its SPEC acceptance criteria pass. Report failures with actual output; do not mark items `Done` on assumption.
- IME (SPEC §6) and accessibility (SPEC §7) checks run on the **native-image build**, not only on the JVM dev shell.
- Performance claims (call cost, frame time, RSS, binary size) require measured numbers, recorded alongside the relevant SPEC item.
