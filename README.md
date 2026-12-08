# ZenVotifier

**Ultra Fast Votifier** for Paper & Folia — by vanes430. The listener and
all vote cryptography run in native Rust, so votes are decrypted and
verified in microseconds instead of on the JVM.

ZenVotifier is built against the PaperMC API and uses the Folia scheduler
APIs directly (global region, entity, and async schedulers) instead of
legacy Bukkit tasks.

The vote listener itself runs in Rust: a small shared library
(`libzenvotifier.so`) loaded in-process by the plugin through the Java
Foreign Function & Memory API — no separate binary or process to run.
It accepts votes on the configured port and performs the RSA decryption
(V1) and HMAC verification (V2) natively, then calls back into the
plugin, which fires vote events for other plugins to listen to — both
ZenVotifier's own event and the NuVotifier-compatible one, with
`provides: [Votifier]` declared in `plugin.yml` so existing
NuVotifier/Votifier listener plugins work unchanged.

```
voting site ──TCP 8192──> libzenvotifier.so (Rust, in-process via FFM)
                              │  RSA decrypt / HMAC verify
                              └─ callback ──> ZenVotifier plugin ──> VotifierEvent (Folia global scheduler)
```

## Protocols

- **V1 (RSA)** — the host writes `VOTIFIER 1`, the client sends one
  256-byte RSA/PKCS#1 v1.5 encrypted block containing
  `VOTE\n<service>\n<username>\n<address>\n<timestamp>`.
- **V2 (HMAC, `enableV2 = true`)** — the host writes
  `VOTIFIER 2 <challenge>`, the client replies with a JSON envelope
  `{"payload": "<inner json>", "signature": "<base64 hmac-sha256>"}` where the
  inner JSON carries `serviceName`, `username`, `address`, `timestamp` and the
  echoed `challenge`. The signature is HMAC-SHA256 over the inner payload
  string using that service's token (falling back to the `default` token).

On success the host replies `{"status":"ok"}`. Votes whose timestamp is
`TestVote` are acknowledged but not forwarded to the event.

## Security

The vote port is internet-facing, so the native host throttles abuse
(VotifierPlus-style `connectionThrottle`): IPs that send `failures`
invalid votes (bad RSA padding, malformed JSON, bad HMAC signature)
within `windowSeconds` are blocked for `throttleSeconds`. At most 64
connections are handled concurrently, each connection has a 5-second
deadline, V2 payloads are capped at 8192 bytes, usernames longer than
16 characters are rejected, and rejection logging is rate-limited so
scanners cannot flood the console. Votes for usernames that have never
joined this server are rejected outright — not queued, not forwarded,
and no event is fired. Prefer V2 wherever possible: V1
votes are encrypted to a public key, so anyone can forge them — HMAC
tokens cannot.

## Deployment

1. Drop `ZenVotifier-<version>.jar` into the server's `plugins/` folder.
   The jar does **not** bundle the native library. On first enable the
   plugin detects the server platform (Windows/Linux × x86_64/aarch64),
   downloads the matching build from the rolling GitHub `latest` release
   into `plugins/ZenVotifier/natives/<platform>/`, and injects it into its
   own jar — later starts extract the embedded copy, so no network is
   needed afterwards. A plugin-version mismatch re-downloads automatically.
2. On first start the native host generates a 2048-bit RSA key pair in
   `plugins/ZenVotifier/rsa/`. Copy the contents of `public.key`
   (Base64-encoded X.509 public key) into your voting site's Votifier
   public key field. Keep `private.key` on the server only.
3. Point your voting service at this server's public IP and the configured
   vote port (default 8192). Open that port in your firewall/panel.

`/zenvotifier reload` restarts the native listener with the current
`config.yml` and `tokens.txt` (RSA keys are kept).

`/zenvotifier fakevote <name> <service>` fires a synthetic vote locally
for `name` via `service` (requires `zen.reload`), following the same
rules as a real vote: if the player is offline and the offline queue is
enabled, the vote stays silent in `offline-votes.json` and its events
only fire after the player joins; otherwise the vote events dispatch
immediately. Handy for testing listener plugins without a real voting
site.

## Configuration (`plugins/ZenVotifier/config.yml`)

```yaml
host: "0.0.0.0"      # vote listener bind address
port: 8192           # vote listener port
enableV1: true       # accept V1 votes (RSA)
enableV2: false      # enable V2 HMAC challenge-response
forwarding:
  Hub:                     # server name is free-form; add as many as you want
    enabled: true
    ip: "127.0.0.1"
    port: 8193
    method: v2             # v1 or v2, may differ per server
    key: ""                # v2: target's token / v1: target's public.key contents
queueOfflineVotes: true   # store votes for offline players (default true)
offlineDelaySeconds: 2    # dispatch queued votes this long after join
```

The single V2 service token is kept OUT of `config.yml` in a separate
`plugins/ZenVotifier/tokens.txt` file (just paste the token in it, `#`
comment lines allowed), generated from the bundled template on first start.

## Forwarding votes to another server

Every server listed under `forwarding:` (named freely, e.g. `Hub` above)
receives every verified vote: the core vote JSON from the voting service
is passed on unchanged, and only the per-connection challenge/signature
(v2) or RSA encryption (v1) is redone per target. Each server declares
its own `method:` (`v1` or `v2` - may differ between servers) and a
single `key:` - the server's V2 token for v2 (the target needs
`enableV2: true`), or its `public.key` contents for v1. Set `enabled: false` on a server to skip it without removing it; servers
with an invalid method or an empty key are skipped with a startup
warning.

## Offline players

With `queueOfflineVotes: true` (default), a vote for a player who is not
online is stored as `pending` in `plugins/ZenVotifier/offline-votes.json`
instead of being dispatched. When that player joins, the queued votes are
dispatched `offlineDelaySeconds` (default 2) after joining and removed
from the file. If the player leaves before the delay elapses, the votes
stay queued for their next join.

## Event API

Every verified vote fires **two** events - pick one style in your listener
(running both would process the same vote twice):

**1. ZenVotifier's own event** - `com.github.vanes430.zenvotifier.event.VotifierEvent`,
carrying `com.github.vanes430.zenvotifier.Vote` (also exposes
`getSourceAddress()`):

```java
@EventHandler
public void onVote(com.github.vanes430.zenvotifier.event.VotifierEvent event) {
    var vote = event.getVote();
    // vote.getServiceName(), vote.getUsername(), vote.getAddress(),
    // vote.getTimeStamp(), vote.getSourceAddress()
}
```

**2. NuVotifier-compatible event** - classes and packages identical to
NuVotifier's API (`com.vexsoftware.votifier.model.Vote` /
`com.vexsoftware.votifier.model.VotifierEvent`, plus the older
`com.vexsoftware.votifier.bukkit.events.VotifierEvent` name), so existing
NuVotifier listener plugins work against ZenVotifier unchanged:

```java
@EventHandler
public void onVote(com.vexsoftware.votifier.model.VotifierEvent event) {
    var vote = event.getVote();
    // vote.getServiceName(), vote.getUsername(), vote.getAddress(),
    // vote.getTimeStamp(), vote.getAdditionalData()
}
```

ZenVotifier is meant to *replace* NuVotifier - do not run both plugins on
the same server, as they provide the same `com.vexsoftware.votifier.*`
classes.

## Build

Requirements: JDK 25 for the plugin jar. The native libraries are built
per platform in CI (Linux via [Forge](https://forge.prismsdk.dev), the
drop-in Rust compiler backend that wraps Cargo with a shared
content-addressed build store) and published as GitHub Release assets
next to the jar; the plugin downloads the one matching its platform on
first start (see Deployment) instead of bundling it.

```shell
forge test --manifest-path rust/Cargo.toml   # Rust host tests
./gradlew build                              # plugin jar (no native code bundled)

# Native library for a specific target, as published by CI:
forge build --release --target x86_64-unknown-linux-gnu --manifest-path rust/Cargo.toml
```
