# Performance sweep

Quick performance wins across the protocol, servers, JSON, reflection, configuration and the build.
Compiled with `gradlew build -x test` (configuration cache on). No tests have run against these changes yet.

## Protocol and routing

- `Protocol.setHandlerRoutes`: the `addOpens` call ran once for every method on the handler class.
  It now runs once per handler.
- `Protocol.wrap`: whether a method takes zero or one argument is decided once at registration, not on every call.
  An `IllegalAccessException` used to be rethrown as its (always null) cause; it is now rethrown itself.
- `SimpleAuthorizationHandler`: fewer map lookups per request (one lookup instead of `containsKey` + `get`, and the
  role scan walks `entrySet()`).

## JSON and serialization

- `Serializer.yaml(JsonObject)` created a new `ObjectMapper` on every call and round-tripped through a JSON string.
  It now writes directly with the YAML mapper, which already serializes `JsonObject`.
- `Serializer.kryo`: the pooled Kryo instance is returned to the pool in a `finally`; exceptions used to lose it.
- `Serializer.describe`: its cache was a plain `HashMap` written on every call (not thread-safe).
  It is now a `ConcurrentHashMap` filled once per class.
- `gzip`/`ungzip` use try-with-resources and `readAllBytes()`.

## Servers and requests

- `RestRequest`: the request path was split twice per request and `basePath` was treated as a regex via `replaceFirst`.
  The path is now split once and the base path is matched literally, which also fixes base paths containing regex
  characters such as `.`.
- `ClusterListener` (bug fix): it split `handler.address()` on commas but registered a consumer for the whole unsplit
  string once per part. It now registers one consumer per address. This changes behaviour for handlers that use
  comma-separated addresses.

## Configuration, regex and logging

- `Configurations.get` (used by every `Configurations.system()` call, including each `ClusterRequest`) no longer
  allocates a lambda and does one map lookup instead of three.
- `Validator` and `RegexComponent`: regexes were compiled on every validation call; they are now compiled once and cached.
- `StreamQuery.matches` compiled the regex once per entry; it now compiles once per query. The clause check stops at
  the first statement that doesn't match.
- `ConsoleLogger`: every log line went through three regex compiles to strip hidden tags; now a single precompiled pattern.

## Gradle (`gradle.properties`)

- Enabled `org.gradle.configuration-cache=true`.
- Daemon raised to `-Xmx2g` with `-XX:+UseParallelGC`.

## Not changed, worth considering

- ~~`prettyEncoding` defaults to `true`, so every JSON response is indented.~~ Now `false`, see `upgrades.md`
  ("`prettyEncoding` off by default").
- ~~`Request.token()` deserializes the token on every call, and the authenticator may call it more than once per request.~~
  Cached per request, see `upgrades.md` ("the token of a request is parsed once"): 510 ns per call before.
- Each `Protocol` creates its own `ConsoleLogger`, and each `ConsoleLogger` calls `AnsiConsole.systemInstall()` in its
  constructor.
- ~~`Method.invoke` could be replaced with `LambdaMetafactory`-generated lambdas for faster routing.~~ Measured, see
  `upgrades.md` ("Benchmark: how the protocol invokes routes"): 2.5 ns faster per call (about 10% of `Protocol.process`) for
  about 17 µs per route at registration. Not worth it.

## Tests to run once the timeout issue is fixed

`ProtocolTest` subclasses, the REST/cluster listener tests, `QueryTest`, the validator tests and the `ConsoleLogger` tests.

## Native transport (epoll) and OpenSSL for TLS (1.4.9)

- `system.yaml` `nativeTransport` (default true) sets `VertxOptions.preferNativeTransport`: the event loops run on
  epoll instead of Java NIO. `sslEngine` (`openssl`, the default, or `jdk`) is the TLS engine of the secure listeners
  (`ListenerSettings.getSslEngine()`, `createHttpServer`, `createNetServer`; REST, websocket, TCP and the status
  service): BoringSSL from netty-tcnative, with ALPN.
- Natives for linux-x86_64 and linux-aarch_64 (`core/build.gradle`): `netty-transport-native-epoll` 4.2.18 (42 KB per
  platform, plus `netty-transport-classes-epoll` 160 KB) and `netty-tcnative-boringssl-static` 2.0.84 (1.3-1.4 MB per
  platform, not transitive: its pom adds every platform). Vert.x 5.2 has the epoll transport built in. It would pick
  io_uring only where epoll is missing or does not load, io_uring is not included.
- `netty-tcnative-boringssl-static` also for windows-x86_64 (1.4 MB): OpenSSL on Windows too; the transport there
  stays NIO (epoll is Linux only, netty has no Windows native transport).
- Fallback: where the natives do not load (macOS, a noexec temp directory; the transport on Windows) Vert.x runs on NIO and the
  listeners on the JDK's engine (`SslEngine.active()`, checks `OpenSSLEngineOptions.isAvailable()` and ALPN). One line
  at startup names both and why a native one is not used, e.g. `Network transport epoll, TLS engine openssl
  (BoringSSL).`; the status report has `vertx.transport` and `vertx.sslEngine`.
- **Fix:** a secure `TcpListener` served plain TCP: Vert.x 5's `TcpServerConfig` needs `ssl: true`, which the HTTP
  server sets from its ssl options and `createNetServer(config, ssl)` does not. `ListenerSettings.createNetServer` sets it.
- Note for consumers: a local build publishes the classifiers (`artifactSelector` in the module metadata, `classifier`
  in the pom), but the metadata JitPack served for the QUIC natives had none (only the classifier-less jars resolved):
  a build on the JitPack artifact should declare the natives itself.
- Tests: `SslEngineIT` (10: native transport and OpenSSL on Linux, the session of the HTTP/2 and TCP servers is
  OpenSSL's or the JDK's as set, the REST, websocket and TCP listeners over TLS with each engine),
  `SystemSettingsTest` (3). With `-Dio.netty.transport.noNative=true -Dio.netty.handler.ssl.noOpenSsl=true` the
  JDK/NIO tests pass and the line reads `Network transport nio (native transport unavailable: ...), TLS engine jdk
  (openssl unavailable: ...)`. The listener ITs, `HttpVersionsIT`, `QuicListenerIT` and `ProxiesIT` pass on epoll
  with OpenSSL.

## A request without a token: no SecureRandom draw

- `Token` gets its placeholder domain (a request without a token, `Request.parseToken`, and every token before its
  domain is set) from a thread-local random UUID instead of `UUID.randomUUID()`: that took the shared SecureRandom
  lock and read `/dev/urandom` on the event loop for each such request (seen in JFR on the authentication and registry
  handlers). The domain stays random and unique; the token is expired and never verified, nothing depended on it
  being unpredictable. Test: `UnverifiedTokenTest` (2).

## Configuration loading off the event loop

- `Configurations.load(core, path, type)` (a `Future`, read on the blocking pool unless loaded, completes on the
  caller's context), `preload(core, Map<path, type>)` (the files of a service in parallel at its start), `cached(path,
  type)` (never reads) and `onReload(core, path, type, listener)` (the new snapshot, on the registering context; returns
  a `Registration`). `get` keeps its signature; a file it reads on an event loop is logged once per path as
  `configuration.blocking` with the milliseconds. The lock of a first load is per path (was the class), so a preload
  reads files in parallel.
- Hot reload reads and parses on the blocking pool (ordered) and then swaps the snapshot; a file that fails to parse
  keeps the previous snapshot and logs the error (it escaped into the watcher before).
- `CoreService.configurations()` (default none): the files of a service, preloaded before its `init` (which now runs
  in the verticle's `start`, right before the service's `start`); a file that fails to load fails the deployment.
- `FileWatcherBuilder.blocking()`: the listener runs on the blocking pool, ordered, for listeners that parse.
- `file.load` log events carry the `thread`.
- Tests: `ConfigurationsTest` (load, preload, cached, reload swap and listener, a bad file, the log on the loop, a
  service's files before its init),
  `FileWatcherIT.blockingListenerRunsOnAWorker`.
