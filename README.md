# ggp-webplayer

Hosted GGP player instances powering `player.ggp.org` and `0..3.player.ggp.org`.

## Architecture

- **Runtime:** Java 21 + Javalin 6.3.0 (`org.ggp.webplayer.WebPlayerServer`) on App Engine Standard Gen 2 (`app.yaml`, `java21`)
- **Shared library:** `org.ggp:ggp-cloud-common:2.0.0` (from `ggp-org/ggp-appengine`) and headless `org.ggp:ggp-base:1.0.0`
- **Functions:** Implements the standard GGP HTTP match protocol with bounded request sizes and `/health` reporting
- **Gamers (3-way A/B rollout):** Hosts listed in `GGP_PROTEUS_HOSTS` (default `3.player.ggp.org`) run `ProteusGamer` (verified GDL join-order optimizer, static goal-clause X-Ray, online symbolic value learner, `IW(1)`/`IW(2)`, Sequential Halving, memory-bounded GRAVE + Implicit Minimax + LGRF/PPA + Dynamic EPT, Killer/History Alpha-Beta fallback, and simultaneous `RM+`); hosts in `GGP_HYBRID_HOSTS` (default `0.player.ggp.org,2.player.ggp.org`) run `AdaptiveHybridGamer`; all other hosts (`1.player.ggp.org`, `player.ggp.org`) continue running unmodified `SampleSearchLightGamer`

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
