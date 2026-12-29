# ggp-webplayer

Hosted GGP player instances powering `player.ggp.org` and `0..3.player.ggp.org`.

## Architecture

- **Runtime:** Java 21 + Javalin 6.3.0 (`org.ggp.webplayer.WebPlayerServer`) on App Engine Standard Gen 2 (`app.yaml`, `java21`)
- **Shared library:** `org.ggp:ggp-cloud-common:2.0.0` (from `ggp-org/ggp-appengine`) and headless `org.ggp:ggp-base:1.0.0`
- **Functions:** Implements the standard GGP HTTP match protocol with bounded request sizes and `/health` reporting
- **Gamers (A/B rollout):** Hosts listed in `GGP_HYBRID_HOSTS` (default `0.player.ggp.org,2.player.ggp.org`) run `AdaptiveHybridGamer` (bounded MCTS-Solver/SUCT + MAST + Alpha-Beta fallback + single-player BFS/SP-MCTS, capped by `GGP_MAX_THINK_MS`); all other hosts (including `1.player.ggp.org` and `3.player.ggp.org`) continue running unmodified `SampleSearchLightGamer`

## Local Development & Deployment

With sibling repositories (`ggp-appengine`, `ggp-base`) checked out alongside:

```bash
# Run tests
../ggp-appengine/tools/ggp test webplayer

# Build staged runtime JARs
../ggp-appengine/tools/ggp build webplayer

# Deploy
../ggp-appengine/tools/ggp deploy webplayer
```

Legacy pre-modernization code is preserved at tag `legacy-gae-java7`.
