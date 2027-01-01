# hive-olympus-emacs

<!-- hive-badges -->

[![Clojars Project](https://img.shields.io/clojars/v/io.github.hive-agi/hive-olympus-emacs.svg)](https://clojars.org/io.github.hive-agi/hive-olympus-emacs)
[![cljdoc](https://cljdoc.org/badge/io.github.hive-agi/hive-olympus-emacs)](https://cljdoc.org/d/io.github.hive-agi/hive-olympus-emacs/CURRENT)
[![release](https://github.com/hive-agi/hive-olympus-emacs/actions/workflows/release.yml/badge.svg)](https://github.com/hive-agi/hive-olympus-emacs/actions/workflows/release.yml)
[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](https://opensource.org/licenses/MIT)

<!-- /hive-badges -->

Olympus in Emacs. This brick has no code: it is one manifest that mounts
`hive-olympus.harness/addon-ctor` for the host `hive.emacs`. The core
(`hive.olympus`) renders the agent grid as one `:ui/show-panel` per tab.
`hive.emacs` exposes no vessel hooks, so the manifest names the core's
built-in eval-port resolver: hive-vessel lowers each panel to one elisp
program, and `hive-emacs.client/eval-elisp!` evaluates it. Each tab is a
`*hive:olympus/tab-N*` buffer.

```
resources/META-INF/hive-addons/hive-olympus-emacs.edn
```

Requires `hive.olympus` and `hive.emacs` mounted in the same hive.

## Typing to an agent: the `s` key in the flow panel

A second manifest,

```
resources/META-INF/hive-addons/hive-olympus-emacs-input.edn
```

mounts `hive-olympus-emacs.input` (addon `hive.olympus.emacs.input`). While
hive.olympus follows an agent (`olympus follow`), pressing `s` in
`*hive:olympus/flow*` asks `Say to <agent>: ` in the minibuffer. The line goes
to that agent's running loop through hive.olympus's `:olympus/say!` hook. The
brick is the vessel layer, so it stamps the origin itself: every say carries
`:origin {:origin/kind :human :origin/principal "human"}` (hive-olympus 0.2.8
refuses a say with no valid origin and never reads a free `:from`). The minibuffer then says `sent to <agent>` or `not sent to <agent>:
<why>`. An empty line or `C-g` sends nothing.

The brick uses hive-vessel's `:ui/prompt`, so nothing reads input inside an
emacsclient eval, which would block emacsclient. The key is bound in the panel
buffer. The answer waits in Emacs (`hive-vessel--replies`) until the next tick
drains it with `:ui/take-replies` over the same eval port. There is one tick a
second (`:input/poll-ms`), and a tick evaluates nothing in Emacs while no agent
is followed. When the follow moves or ends, the key is withdrawn; a line typed
just before the move still goes to the agent it was typed to.

Config: `:input/eval-fn` (default `hive-emacs.client/eval-elisp!`),
`:input/key` (default `"s"`), `:input/poll-ms` (default 1000; 0 runs no
ticker), `:input/from` (the origin's principal, default `"human"`).

Needs hive-vessel >= 0.2.6 (`:ui/prompt`), and hive-olympus >= 0.2.8
(`:olympus/say!` with the host-stamped origin, and `:olympus/panels`).

### Live check (operator)

1. Make sure the running hive has hive-vessel with `:ui/prompt`,
   hive-olympus with `olympus/flow` and `:olympus/say!`, and hive-agent with
   `hive-agent.flow`. Then mount `hive.olympus.emacs.input` (for example,
   `hot inject path=<this checkout>`).
2. Spawn a throwaway ling with a long task (for example, "count to 50, one
   shout per number, sleeping between them").
3. Run `olympus follow agent=<ling id>`. `*hive:olympus/flow*` shows its loop.
4. In that buffer, press `s`, type `stop counting and report where you are`
   and press RET. The minibuffer says `sent to <ling id>`.
5. Within the next turn the flow panel shows `message from human: ...`, and
   the ling answers it.
6. Press `s` and then `C-g`: nothing is sent. Kill the ling and press `s`
   again with any line: the minibuffer says why it was not sent.
7. Run `olympus unfollow`. `s` in a re-opened flow buffer is no longer bound
   (`C-h k s` shows `self-insert` or undefined).
`io.github.hive-agi/hive-vessel` is a runtime dependency of this brick,
because `hive.emacs` does not bring it.

## Test

hive-olympus is not yet published, so point at a sibling checkout:

```
clojure -Sdeps "$(cat local.deps.edn)" -M:test
```

with an untracked `local.deps.edn`:

```clojure
{:deps {io.github.hive-agi/hive-olympus {:local/root "../hive-olympus"}}}
```

## Real Emacs probe

Starts a private `emacs -Q --fg-daemon=olympus-probe`, delivers a six-agent
stub grid into it through the shipped manifest, reads both tab buffers back
and kills the daemon. It never touches your own Emacs session.

```
clojure -Sdeps "$(cat local.deps.edn)" -M:probe
```

MIT licensed.
