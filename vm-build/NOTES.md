# PHANTOM — VM build notes

How the Android app is built in this VM, and why it differs from a normal
checkout. The delivered project (settings.gradle.kts, build files) is
standard and builds normally on any machine with internet access; this
file documents only the VM-specific workaround.

## The blocker: Gradle cannot fetch from Maven Central in this VM

Gradle's Apache HttpClient gets "Connection reset" for every external
host through the egress proxy, while curl and plain Java
HttpsURLConnection succeed through the same proxy. Diagnosed 2026-11-22:

- The egress proxy `hatch-egress-proxy:3128` is **IPv6-only**
  (`fd8b:4f84:7d32:99::1`, no IPv4 address). Gradle needs
  `-Djava.net.preferIPv4Stack=true` for daemon IPC, but then cannot
  reach the IPv6-only proxy; without the flag the daemon cannot
  communicate ("Could not receive a message from the daemon").
- The proxy does **not** MITM (real Let's Encrypt cert for
  repo.maven.apache.org seen via openssl), does **not** require auth
  (curl without auth got 200), and does **not** block on User-Agent
  (raw CONNECT tests with no UA, curl UA, Apache-HttpClient UA and
  Java UA all returned 200).
- Plain Java HttpsURLConnection through a socat forwarder fetched the
  Ktor POM with 200. Gradle still fails through the same forwarder —
  most likely TLS ClientHello fingerprint filtering of Gradle's
  HttpClient. The ClientHello-capture diagnostic was abandoned as
  low-payoff.
- The proxy credential in env vars **rotates between runs** — never
  store it; parse from env at runtime if ever needed (not needed:
  auth is optional).

A socat forwarder (`TCP4-LISTEN:3129` → `TCP6:[fd8b:...]:3128`) was
started to let IPv4-only clients reach the proxy; it helps curl/Java
but **not** Gradle, so the chosen build path is offline Gradle against
a curl-populated local Maven repo.

## The workaround: offline Gradle + local Maven repo

`~/maven-local-repo` holds every artifact the build needs, fetched by
curl (which works through the proxy). The resolver script resolves the
full transitive closure of the roots in `roots.txt`:

```
cd ~/workspace/phantom
python3 vm-build/fetch-deps.py      # resolves + downloads into ~/maven-local-repo
```

To build the app in this VM, swap in the local-repo settings, build
offline, then restore the public settings:

```
cd android-host
cp settings.gradle.kts /tmp/settings.gradle.kts.public
cp ../vm-build/settings.gradle.kts.localrepo settings.gradle.kts
export JAVA_HOME=$HOME/jdk17 ANDROID_HOME=$HOME/android-sdk ANDROID_USER_HOME=$HOME/.android
export GRADLE_OPTS="-Xms256m -Xmx2g -XX:MaxMetaspaceSize=512m -Djava.net.preferIPv4Stack=true"
$HOME/gradle-8.13/bin/gradle assembleDebug --offline
cp /tmp/settings.gradle.kts.public settings.gradle.kts
```

Notes:

- Run the Gradle binary directly (`~/gradle-8.13/bin/gradle`); never
  the wrapper download (the wrapper would try to fetch Gradle itself).
- `ANDROID_USER_HOME=$HOME/.android` so the debug build signs with the
  preserved debug keystore (`~/.android/debug.keystore`, backup at
  `~/workspace/phone-bridge/debug.keystore`). Do NOT generate a new
  signing key — a different key forces an uninstall (wiping app data)
  before the new APK can install over the old one.
- The local-repo settings file locates the repo via the `HOME` env var,
  not the JVM's `user.home` property: this VM runs as root, so the JVM
  reports `user.home=/root` while the repo is at
  `/home/hatch/maven-local-repo`. (Gradle's own user home is
  `/root/.gradle` for the same reason; that is fine, leave it alone.)
- If a build fails with "Timeout waiting to lock journal cache", a stale
  Gradle daemon is holding the lock (e.g. orphaned by a killed build):
  run `$HOME/gradle-8.13/bin/gradle --stop` and retry. Check first that
  the daemon is idle (low CPU time) and not another agent's active build.
- **Kotlin compile daemon warnings are harmless.** Every build prints
  "Failed connecting to the daemon in 4 retries / Could not connect to
  Kotlin compile daemon" (the daemon cannot connect back over localhost
  in this sandbox); the Kotlin plugin falls back to in-process
  compilation and the build succeeds. `kotlin.daemon.jvm.options` in
  gradle.properties carries the IPv4 preference but does not silence it.
- **Test executor needs IPv4 too.** The forked test JVM talks back to
  the Gradle daemon over localhost; without
  `tasks.withType<Test> { jvmArgs("-Djava.net.preferIPv4Stack=true") }`
  (in app/build.gradle.kts) the executor exits before running any tests
  and no test results are written at all.
- The resolver (`fetch-deps.py`) downloads every version referenced
  anywhere (Gradle resolves conflicts per-configuration itself), plus
  parent POMs and import-scope BOMs — Gradle needs those POMs in the
  repo to parse child POMs offline. Artifacts resolved dynamically by
  plugins (KSP's `symbol-processing`, the Kotlin compiler plugins) are
  not referenced by any POM and must be listed as explicit roots in
  `roots.txt` (they are, with comments).
- Gradle heap `-Xmx2g -XX:MaxMetaspaceSize=512m`: cold AGP builds OOM
  on the small default heap (see `~/workspace/phone-bridge/vm-build/NOTES.md`).
- The npm registry is reachable from this VM, so the website build
  (`npm install && npm run build`) needs no workaround.
- When adding a dependency: add its coordinate to `roots.txt`, re-run
  `fetch-deps.py`, then build. Bump pinned versions in the root
  `build.gradle.kts` and `roots.txt` together.

## Ktor 2.3.12 API gotchas (hit in Phase 3)

Do not trust Ktor examples written for other versions — verify against
the jar in `~/maven-local-repo` (`javap` works):

- `ApplicationResponse` has **no** `header(name, value)` method. Set
  response headers with `response.headers.append(name, value)`.
- `MultiPartData.forEachPart` and `PartData.FileItem.streamProvider`
  live in `io.ktor.http.content`, not `io.ktor.server.request` — they
  need explicit imports (`forEachPart`, `streamProvider`).
- `HttpResponse` has **no** `bodyAsBytes()` in 2.3.12 (only
  `bodyAsText()` and `bodyAsChannel()`). In tests use
  `response.body<ByteArray>()` (`io.ktor.client.call.body`).
- `Route.handle { }` is a **member** of `Route`, not a top-level
  function — no import; call it inside a `route(...) { }` block.
- `StatusPagesConfig.statusWithContext` exists in the jar but does
  **not** resolve from Kotlin in this build (unresolved reference).
  Do not use it; see the catch-all note in `docs/architecture.md`.
- kotlinx-serialization `Json` omits defaulted fields unless
  `encodeDefaults = true` — the server sets it so the wire matches
  the shared contract (see `docs/architecture.md`).
- `HttpHeaders` has **no** `XContentTypeOptions`, `XFrameOptions`,
  `ReferrerPolicy` or `ContentSecurityPolicy` constants in Ktor
  2.3.12 (they arrived in Ktor 3.x). The security-headers intercept
  in `PhantomServer.kt` uses string literals via private consts.
- kotlinx-serialization's `JsonElement.contentOrNull` is **not**
  available in the pinned version — test code checks `JsonNull`
  explicitly instead (`element is JsonNull`).
- A sealed-interface result that is a `data class` (e.g.
  `PasswordChangeResult.TooWeak`) cannot be used as a `when` branch
  pattern on its own — write `is PasswordChangeResult.TooWeak ->`
  and read its fields from the smart-cast subject.
