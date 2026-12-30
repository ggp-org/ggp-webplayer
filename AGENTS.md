# Agent & Contributor Rules (`ggp-webplayer`)

Read `../ggp-appengine/COMPATIBILITY.md` before modifying HTTP handling or gamer execution.

## Non-Negotiable Invariants
1. **Strict GGP gaming protocol compliance**:
   - Accept standard GGP messages (`INFO`, `PREVIEW`, `START`, `PLAY`, `STOP`, `ABORT`) via `ggp-base` `RequestFactory` over both plain `http://` and `https://` (`secure: optional` in `app.yaml`).
   - Respond with `Content-Type: text/acl` and spec-compliant tokens (`((name ...) (status ...))`, `ready`, legal move term, `done`, `nil`).
   - Respect match clocks (including clamping `startClock` and `playClock` safely within the runtime request deadline) and persist match state transitions before thinking so timeouts cannot cause illegal-move cascades.
2. **Keep `app.yaml` on `instance_class: F1`** unless explicitly asked otherwise.

Run `../ggp-appengine/tools/ggp check` before committing or deploying.
