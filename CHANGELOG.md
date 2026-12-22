# Changelog

## 2.0.0 (2026-12-22)

A new, idiomatic API. Assignment, exposure, publish and refresh behaviour and the wire format are unchanged from 1.x,
except for custom objects in attribute and goal values, list and map attributes in audience conditions, and switchback
attributes with maps, lists or arrays nested deeper than 64 levels (see Breaking changes).
See [MIGRATING.md](MIGRATING.md) for every 1.x API and its 2.0 equivalent, and [SUPPORT.md](SUPPORT.md) for the 1.x
support window.

### Breaking changes

- Java 11 or later. `core-api-java6` is not continued in 2.x (it stays on the 1.x line).
- `ABsmartlyClient.builder()` replaces `ABSmartly`, `ABSmartlyConfig`, `Client`, `ClientConfig` and `DefaultHTTPClientConfig`.
- `ContextOptions` (immutable builder) replaces `ContextConfig`.
- `client.context(options)` blocks until ready and throws `ContextLoadException` on failure; `contextAsync`,
  `newContext` and `context(options, data)` cover the other cases. `ContextState state()` replaces
  `isReady/isFailed/isClosing/isClosed/isFinalizing/isFinalized`, and `failure()` replaces `readyError()`.
- Accessors drop `get`: `treatment`, `unit`, `units`, `attribute`, `attributes`, `override`, `customAssignment`,
  `experiments` (now a `List`), `customFieldKeys` (now a sorted `List`), `customFieldValue`, `customFieldType`,
  `variableKeys`, `pendingEventCount`, `data`. Collections are unmodifiable snapshots.
- `ContextEventLogger` is replaced by typed events (`ReadyEvent`, `RefreshEvent`, `ExposureEvent`, `GoalEvent`,
  `PublishEvent`, `CloseEvent`, `ErrorEvent`) through `onEvent(listener)` on the client or a context, and
  `events()` as a `java.util.concurrent.Flow.Publisher`. The contract:
  - Listeners are called synchronously, on the thread that raised the event, as 1.x called `ContextEventLogger` and
    as javascript-sdk calls its event logger; a slow listener slows that call. READY, REFRESH, ERROR and CLOSE are
    raised after their future completes, so a listener may wait on it.
  - Streams are best effort and asynchronous, and never deliver inside the SDK call that raised the event or closed
    the stream: a subscriber receives only events raised after it subscribes. A context's stream ends with its
    `CloseEvent`, before `closeAsync()` completes. When the client closes, its stream admits no new event (from any
    context), delivers what it admitted, then calls `onComplete`.
  - `close()` and `closeAsync()` never wait for stream delivery (unless the client's executor's `execute()` itself waits
    for the task); `close()` called from a listener or subscriber starts the close and returns, so it cannot deadlock.
  - Callbacks must not block waiting for another `close()` caller's future or for a stream's `onComplete`: neither is
    guaranteed to progress while they wait. A listener or subscriber registered while an event is being delivered may
    or may not receive that event.
  - A delivery the client's executor refuses (shut down or saturated) runs on the SDK's own pool, so a subscriber
    still gets its events and its `onComplete`.
  - `client.close()` from a listener or subscriber does not wait for its scheduler. It cancels the automatic publishes
    and refreshes still waiting for their delay; one already due but not yet started may still run after it returns.
    Called from any other code, including a continuation of the SDK's futures, `close()` waits as usual.
- Unchecked `ABsmartlyException` hierarchy (`ContextNotReadyException`, `ContextClosedException`,
  `ContextLoadException`, `UnitAlreadySetException`, `HttpStatusException`, `TransportException`,
  `RequestTimeoutException`, `DecodingException`). Blocking methods throw the cause, never `CompletionException`.
- `Transport` replaces `HTTPClient`; the default `JdkHttpTransport` uses `java.net.http`. It retries like the 1.x
  Apache client (502/503, dropped connections and connect timeouts, up to 5 times with the same back-off; a refused
  connection is not retried) and follows redirects only within the same origin, so the API key never
  reaches another host (1.x's Apache client followed cross-host redirects). Differences: when its connection is reset
  the JDK client also retries a GET once on its own, a connect timeout that exhausts the retries raises
  `RequestTimeoutException`, and the 1.x keep-alive, connection-pool and security-provider settings are gone.
  As with the 1.x client, a response that arrived is delivered even when the executor refuses the hand-off, so an
  accepted publish is never resent; closing the transport releases its `HttpClient` (shut down on JDK 21+); and a
  header value the JDK rejects (for example an API key with a stray character) is named in the error by its header
  only, never by its value.
- The JSON model (`com.absmartly.sdk.json`) and `jsonexpr` packages are internal; the public `ContextData`, `Exposure`
  and `Goal` value types replace them in the API.
- Dependencies: Apache HttpClient 5, jsr305 and findbugs-annotations are gone; Jackson is shaded and relocated; SLF4J
  2.0; JSpecify nullability annotations on every public type.
- Brand spelling `ABsmartly` in type names and messages ("ABsmartly Context is not yet ready").
- Attribute and goal-property values that are your own objects publish differently: the shaded Jackson does not see
  your Jackson annotations (`@JsonProperty`, `@JsonIgnore`...) or `JsonNode` types, so such a value is written from
  its bean properties, and a field you excluded with `@JsonIgnore` is published. Pass maps, lists and scalars, or
  convert first (for example `mapper.convertValue(value, Map.class)`). Strings, numbers, booleans, maps, lists,
  sets, arrays, `BigDecimal`, `UUID` and `Path` publish as before.
- **This can change assignment for running experiments.** An audience or assignment-rule condition now compares a list
  or map attribute with a list or object value by content, whatever the attribute's `List` or `Map` class, as
  javascript-sdk does. In 1.x a list attribute matched only if the value itself was exactly an `ArrayList`, and a map
  only if it was exactly a `LinkedHashMap` (lists and maps nested inside it already compared by content). So a
  `List.of(...)`, `Arrays.asList(...)` or `HashMap` attribute now matches an equal list or object in an `eq` condition,
  and `in` compares it with each candidate the same way. As in 1.x, though, an `in` search over a list or map attribute
  stops at the first non-boolean candidate that differs from it. The whole audience filter then fails and is logged and
  treated as a mismatch; in an assignment rule, that rule is skipped and the next one is tried. A `true` candidate
  matches any list or map attribute whenever the search reaches it, even in a list of only booleans. So a list attribute
  matches in `in` when, before any differing non-boolean candidate, the search reaches either `true` or a candidate
  equal to it. Under an enforced audience, a unit that got variant 0 can now be randomized normally, and its exposures
  change.
- **Audiences and assignment rules see an attribute as its published JSON**, at any depth, whether it was set from a
  `Map` or from your own object, so equivalent inputs always target alike. A number compares as the same literal in
  the audience would: a `1L` or `5` inside a list publishes `1` or `5` and now equals that literal (in 1.x, numbers
  inside lists and maps compared by Java type, so `1L` did not equal `1`), a `BigDecimal` `1.10` equals `1.1`, and
  `-1E-400` equals the literal `-1E-400`. A value without a JSON number form targets as what it publishes: `NaN` and
  infinite doubles as strings, a `Character` as a string. Switchback cluster keys are read from the published value.
- **Switchback cluster paths have no depth limit**, as in the Collector and javascript-sdk. In 1.10, an
  attribute with maps, lists or arrays nested deeper than 64 levels, on the cluster path or in any other field, had no
  cluster, so its units got variant 0 and no exposure. Those units are now served and exposed. 1.10 did not count levels
  inside your own objects, so those are served as before.
- **Attributes are captured as JSON at set time**, including on the options builder. Targeting, switchback keys and
  all publishes use that capture. Mutating a supplied value has no effect until you set it again. An iterator's
  remaining elements are read once and included in every publish, starting with the first. Attribute accessors return
  captured JSON values rather than caller-owned objects. Values that cannot be captured as JSON are rejected at set
  time with `IllegalArgumentException`.

### Added

- Switchback serving (cluster-defined switchbacks, see [SWITCHBACK.md](SWITCHBACK.md)), as in 1.10.0, and holdouts.
- `track(goal, Object)` and `setAttributes(Object)` take any object of yours (a POJO, or on Java 16+ a record),
  serialized by the shaded Jackson (2.13) into exactly the JSON the equivalent `Map` gives, and targeting the same way
  (see Breaking changes): a `byte[]` is its Base64 string and a `Date` its epoch milliseconds. A `float`'s written
  decimal is the JDK's `Float.toString`, which can differ between JDKs (`2.2856919E9` on 11, `2.285692E9` on 21), so
  for targeting on exact values prefer `double` or `BigDecimal`. `attribute()`, `attributes()` and goal properties
  return an object's decimals as plain `BigDecimal`. A value that does not map to a JSON object throws
  `IllegalArgumentException`. The SDK stays compiled for Java 11; CI runs a records test on JDK 17 and 21.
- `setUnit`, `setUnits`, `setAttribute`, `setAttributes`, `setOverride`, `setOverrides`, `setCustomAssignment` and
  `setCustomAssignments` return the context, for chaining.
- Typed variables: `variable(key, default)` typed by the default, `variable(key, Class, default)` mapping JSON objects
  to your class, and `peekVariable` twins.
- `clearOverride`, `clearCustomAssignment`, `overrides()`, `customAssignments()`, `track(goal)`.
- `ContextData.toJson()`/`fromJson()`.
- `JdkHttpTransport.Builder.requestTimeout(Duration)`.
- R8/ProGuard consumer rules in the jar (`META-INF/proguard/absmartly-core-api.pro`); R8 applies them
  automatically. 1.x rules for `com.fasterxml.jackson.**` and `com.absmartly.sdk.json.**` can be removed.

### Includes the 1.10.x fixes

2.0.0 carries every change of 1.10.0, 1.10.1 and 1.10.2 (below), in the 2.0 API:

- Compressed context responses (1.10.2): the default `JdkHttpTransport` sends `Accept-Encoding: gzip` on the context
  `GET` (`gzip, br` when the optional `org.brotli:dec` artifact is on the classpath) and decodes the response as its
  `Content-Encoding` says. A body it cannot decode, that fails to decode or that would decode to more than 64 MB is
  returned as received, with a warning. A `GET` that carries your own `Accept-Encoding`, and every `PUT` (publish), is
  sent and returned unchanged. A custom `Transport` is not affected. See
  [Compressed context responses](README.md#compressed-context-responses).
- A cached assignment is re-checked once per attribute change, not on every read after `setAttribute` (1.10.1).
  In 2.0, explicitly set the attribute again to capture any changes to the caller's value.
- A switchback field of the wrong JSON shape is read as null with a warning instead of failing the context (an
  unreadable `switchbackClusterValues` allow-list never widens eligibility: a value that is not a list admits no
  cluster, an entry that is not a string, number or boolean matches no cluster while the valid entries of the same
  list still match, and `null`, absent and `[]` still admit every cluster, as in javascript-sdk. A number entry is
  compared as written in the JSON, so `1e0` matches the cluster `1e0`, not `1`, unlike javascript-sdk, which compares
  `String(number)`; the Collector serves strings), and
  without a switchback in the context data, reads do not consult the clock (1.10.0). The typed `variable` and
  `peekVariable` reads follow the same rule.
- Concurrent first `treatment` or `variableValue` calls for the same experiment record one exposure (1.10.0).

### Changed from 1.x (not breaking)

- Context data with `"experiments": null` or `"holdouts": null` loads as no experiments or holdouts, as javascript-sdk
  reads it. 1.x failed such a context (`FAILED`, with a `NullPointerException` as its error).
- `PublishEvent.toJson()` is the exact body the publish sent: it is encoded once, so a goal property that serializes
  differently on a second read can no longer make the event disagree with the request, or suppress the event.

## 1.10.2 (2026-12-14)

### Added

- Brotli (`br`) responses are decoded when the optional `org.brotli:dec` artifact (MIT licence, about 100 KB, pure Java, no dependencies) is on the classpath. The SDK declares it as an optional dependency, so it is not installed unless you add it yourself. See [Compressed context responses](README.md#compressed-context-responses).

### Changed

- The default HTTP client (`DefaultHTTPClient`, used unless you pass your own `HTTPClient`) now asks for compressed responses: every `get`, which the SDK uses to fetch the context, sends `Accept-Encoding: gzip` (`gzip, br` with `org.brotli:dec`), and the response is decoded as its `Content-Encoding` says. Earlier versions sent no `Accept-Encoding` and failed to load a context that a server or proxy sent gzip-compressed anyway. Affected: applications that use the default HTTP client; custom `HTTPClient` implementations are not affected.
  - A response without `Content-Encoding` is read as before. One whose `Content-Encoding` the SDK cannot decode (for example `br` without `org.brotli:dec`, or `zstd`), that fails to decode, or that would decode to more than 64 MB is returned as received, as before, with a warning in the log.
  - If you pass your own `Accept-Encoding` header to `get`, it is sent unchanged and the body is returned as received, as before. `put` and `post` (publishing) are not changed.
  - httpclient5 5.6 and later negotiate and decode compression themselves, with br only through Brotli4j. The default HTTP client turns that off through its request configuration, so the SDK's own negotiation and decoding, which match its `Accept-Encoding`, are the only ones on every httpclient5 version, also after shrinking with R8 or ProGuard. Losing httpclient5's own compression handling affects only applications that already resolve httpclient5 5.6 or later instead of the declared 5.1.3 (the new `get` negotiation above applies to every application). For them, a default `get` now negotiates only the SDK's codings (gzip, and br with `org.brotli:dec`) instead of httpclient5's `gzip, x-gzip, deflate`, so deflate is no longer requested or decoded. On the raw paths, 1.10.1 let httpclient5 add `Accept-Encoding: gzip, x-gzip, deflate` to `put` and `post` and decode their responses, and decode the response of a `get` that carried your own `Accept-Encoding`. 1.10.2 adds no `Accept-Encoding` to `put` and `post` and returns those bodies as received. Headers you pass are still sent unchanged.

## 1.10.1 (2026-12-10)

### Changed

- An attribute value that you change in place after setting it (for example a `Map` you keep and modify), or a custom `AudienceMatcher` whose result changes on its own, is now only picked up by the check on the first read after a later `setAttribute` call (for any attribute). A change made after that check is no longer picked up by later reads; 1.7.0 to 1.10.0 picked it up only because they re-checked on every read after a `setAttribute`. To apply such a change, call `setAttribute` again. This matches the JavaScript SDK. Experiment data edited in place through `getData()` behaves the same way. Treat the installed `ContextData` as read-only, and use `refresh()` to install changed experiment data.

### Fixed

- After `setAttribute`, every later `getTreatment`, `peekTreatment`, `getVariableValue` or `peekVariableValue` re-checked the audience and assignment rules of the experiment it read, rebuilding the attribute map each time, until the assignment was rebuilt (about 0.6-1.4 us and 1.9-2.6 KB per read, depending on the attributes and rules, instead of about 60 ns and no allocation). Once a check confirms a cached assignment, later reads reuse that result until an attribute is set or a refresh installs new experiment data. For attributes set with `setAttribute`, assignments and exposures are the same as in 1.10.0: an attribute change that flips an audience or assignment-rule result is still applied on the next read, with the same variant and exposure 1.10.0 gives. Affected: `core-api` 1.7.0 to 1.10.0 and `core-api-java6` 1.8.0 to 1.10.0.

## 1.10.0 (2026-11-24)

This release is backwards compatible with 1.9.0: the public API only gains members, and experiments that are not switchbacks are assigned, exposed and published exactly as in 1.9.0.

### Added

- Switchback experiments. An experiment served with `randomizationType: "switchback"` is assigned per cluster and time period instead of per unit: `getTreatment`, `peekTreatment`, `getVariableValue` and `peekVariableValue` return the variant of the current period, and the SDK records one exposure per period. The cluster is the value of the attribute path that the experiment's `switchbackClusters` links to one of the context's units. There is no new method to call. See [SWITCHBACK.md](SWITCHBACK.md) for the serving rules.
- `Experiment` fields for switchbacks: `randomizationType`, `switchbackClusters`, `switchbackClusterValues`, `switchbackStartAt`, `switchbackPeriodMs`, `switchbackCarryoverDurationMs`, `switchbackBurnInDurationMs`, `switchbackBurnOutDurationMs`, `switchbackDesignType` and `switchbackEstimand`, and the static helper `Experiment.orderedEquals`. On an experiment that is not a switchback, `randomizationType` is absent (null) or `"unit"`, and the `switchback*` fields are normally null.
- The `com.absmartly.sdk.internal.Switchback*` classes that implement the serving rules, and `com.absmartly.sdk.json.SwitchbackFieldDeserializer`, which reads a switchback field of the wrong JSON shape (for example an object where a string or number is expected) as null with a warning instead of failing the context, so every payload 1.9.0 decodes also decodes in 1.10.0. `SwitchbackFieldDeserializer` is public so that the README's ProGuard rule keeps it. None of these classes are part of the supported API.

### Changed

- Switchback experiments are now served as switchbacks. 1.9.0 ignores the switchback fields and gives a switchback experiment a sticky per-unit assignment on its `unitType` (or nothing, without one), which does not follow the experiment's schedule. Affected: only applications that receive switchback experiments; after upgrading, their units get the period's cluster variant and their exposures follow the schedule. Holdouts never apply to a switchback.
- `Experiment.equals` and `hashCode` also compare the switchback fields, and compare `switchbackClusters` in its declared order, and `Experiment.toString` lists them. Two `Experiment`s that differ only in these fields were equal in 1.9.0. Affected: code that compares, hashes or parses the string form of `Experiment` objects from context data.
- With a switchback in the context data, reads consult the clock once per call to find the current period; without one, they do not, as in 1.9.0.

### Fixed

- Concurrent first calls to `getTreatment` or `getVariableValue` for the same experiment could each record an exposure; now only one is recorded.

## 1.9.0 (2026-11-16)

### Changed

- **This changes assignment for running experiments.** Audiences and assignment-rule conditions now always evaluate against the configured `application` and `environment` names, regardless of `ContextConfig.setIncludeSystemAttributes`. In 1.7.0 and 1.8.0, an `application` or `environment` condition was evaluated against a missing value unless `includeSystemAttributes` was enabled or you set that attribute yourself. How a condition treats a missing value depends on the condition. A condition such as an equality check never matches a missing value, so with the default settings and Audience enforced (`audienceStrict`), a unit got variant 0 even when its application or environment matched the condition, and even when the experiment was full-on. After upgrading, such a unit is randomized normally (or gets the full-on variant). A condition that does match a missing value, such as a `null` check, matched before and may no longer match. In both cases, exposures for these experiments can change.
  - An attribute you set with the same name, at any time (including after the context is created, which re-checks cached assignments), takes precedence in conditions. It does not change the environment that assignment rules are scoped to, which is always the configured one. Names that are unset or empty are left out.
  - These names are not real attributes: they are not published (the collector adds `application` and `environment` to every event server-side) and `getAttributes()`/`getAttribute()` do not return them.
  - Contexts created with the public `Context.create`, or through an `ABSmartly` with no client configured, have no configured `application` or `environment`, so conditions only see attributes that you set with these names.
- **The SDK no longer provides `app_version`.** `ClientConfig.setApplicationVersion` only sets the `X-Application-Version` request header. In 1.7.0 and 1.8.0, with `includeSystemAttributes` enabled, it was also available to audiences and rule conditions as `app_version`; conditions on `app_version` now evaluate against a missing value unless you set `app_version` yourself, so their outcome can change. An `app_version` attribute you set yourself is still used and published like any other attribute.
- `ContextConfig.setIncludeSystemAttributes(true)` now adds only `sdk_name` and `sdk_version` to every publish, no longer `application`, `environment` or `app_version`. Attributes you set yourself with those names are still published. The option is still accepted so existing code compiles and runs unchanged. Disabled by default.

### Fixed

- The context `GET` request now sends the same SDK headers as the publish (`X-API-Key`, `X-Application`, `X-Environment`, `X-Application-Version` and `X-Agent`). Query parameters are unchanged.

## 1.8.0 (2026-11-11)

### Breaking change

- `core-api` now uses `java.util.concurrent.CompletableFuture`, `CompletionStage` and `CompletionException` and the `java.util.function` interfaces in its API instead of their `java8.util` backports from streamsupport, and no longer depends on streamsupport. It requires Java 8 or later, or Android API level 24 or later.
  - Affected: code that names `java8.util.concurrent.*` or `java8.util.function.*` types from the SDK API, for example `CompletableFuture<Context> f = context.waitUntilReadyAsync()`, and code that implements `HTTPClient`, `ContextDataProvider` or `ContextEventHandler`.
  - What to do: replace those imports with the `java.util.concurrent` and `java.util.function` types of the same name. Code that only uses the blocking API just needs to be recompiled.
  - Java 6 and 7, and Android below API level 24: depend on the new `com.absmartly.sdk:core-api-java6` artifact instead of `core-api`. It has the same API with the backport types, so no code changes are needed.

### Changed

- With `core-api`, `*Async` stages and the static `CompletableFuture` methods work on Java 24 and later without an explicit executor. The futures `core-api` returns are plain JDK futures whose default executor is the JDK's common pool. The restrictions on Java 24 and later described under 1.7.0 now only apply to `core-api-java6`.

## 1.7.0 (2026-11-11)

### Release signing

- Releases are now signed with a new key, `7BFDD7D4127C4C99B779DCBA009F94BC0D0D92F8` (Absmartly <sdks@absmartly.com>, published on keys.openpgp.org). The key that signed 1.6.3, `E06D1BDE151F5F9A79E44DC74D51393871C0131A`, expired on 2026-11-05. If you verify signatures against a pinned key, add the new one.

### Added

- Custom assignment rules. An experiment's `assignmentRules` are evaluated in order, and the first matching rule takes precedence over holdout suppression, audience targeting, traffic allocation and custom assignments. Holdouts are still evaluated and still record their own exposures. An `assign` rule gives a fixed variant and a `split` rule randomizes the unit over its own percentages. If the first matching rule's variant is out of range, or its split does not have one percentage per variant, normal assignment applies and later rules are not tried. Rules can be scoped to environments, and rule-assigned exposures are flagged `ruleOverride` so the backend can exclude them from analysis. `setOverride()` still wins over every rule. An `assignmentRules` value that is not a JSON string, or not valid JSON, is ignored for that experiment only.
- `semver_eq`, `semver_gt`, `semver_gte`, `semver_lt` and `semver_lte` operators for audience filters and rule conditions.
- `ContextConfig.setIncludeSystemAttributes(true)` makes `application`, `environment` and `app_version` available to audience filters and rule conditions, and adds `sdk_name`, `sdk_version`, `application`, `environment` and `app_version` to every publish (`app_version` only when an application version is set and is not `0`). Disabled by default.
- `ClientConfig.setApplicationVersion`. A whole-number version is sent as `X-Application-Version` (previously always `0`); any other version, such as `2.4.1`, is sent as `0` because the collector only accepts whole numbers, and is still available as `app_version`. A blank version counts as unset.
- `Exposure.ruleOverride` and `Experiment.assignmentRules`. Contexts created through `ABSmartly` get the environment that rules are scoped to from the configured client. Contexts created with the public `Context.create`, or through an `ABSmartly` with no client configured, have no environment: rules scoped to environments never match, and system attributes carry only `sdk_name` and `sdk_version`.

### Changed

- The `X-Agent` header is now `absmartly-java-sdk/<version>` instead of `absmartly-java-sdk`.
- Unit UIDs can be strings or numbers. `ContextConfig.setUnit` and `Context.setUnit` accept a `Number` in addition to a `String`. New `getUnitValue` and `getUnitValues` accessors retain the original numeric type; the existing `getUnit` and `getUnits` accessors remain source- and binary-compatible and return numeric UIDs in their string form. A numeric UID is hashed as its value rounded to an integer (`125.75` hashes as `"126"`), including `"-0"` and exponential forms for large values. Mutable `Number` types such as `AtomicInteger` are rejected.
- `refresh()` on a context whose initial load failed is a successful no-op: it does not fetch and logs no event.

### Fixed

- Contexts work on Java 24 and later. 1.6.3 ran its internal async steps on the `CompletableFuture` backport's default pool, which cannot initialize on those JDKs, so `waitUntilReady()` failed with `NoClassDefFoundError: Could not initialize class java8.util.concurrent.TLR`. Without `ClientConfig.setExecutor`, the SDK now uses its own pool of daemon threads, and that pool is also the default executor for `*Async` stages chained with instance methods on the futures the SDK returns. On Java 24 and later, an executor is still required for the static `CompletableFuture.supplyAsync`, `runAsync`, `allOf` and `anyOf` calls in user code, for futures from `minimalCompletionStage()`, and for `*Async` stages on futures that user code creates, including those from a custom `HTTPClient`, `ContextDataProvider` or `ContextEventHandler`.
- Numeric-to-string conversion in audience expression operators (`eq`, `in`, `match`, etc.) is now independent of the JVM default locale. `ExprEvaluator.stringConvert` formatted numbers with the default-locale `DecimalFormatSymbols`, so on a comma-decimal JVM (for example `Locale.GERMANY`) a numeric `2.5` converted to `"2,5"`, changing how numbers compared against their string form depending on the server's locale. It now uses `Locale.ROOT` symbols; output on an en-US JVM is unchanged and matches the JavaScript SDK.
- Unit UIDs containing supplementary characters (emoji and other code points outside the Basic Multilingual Plane) are now hashed as standard UTF-8, matching the other SDKs. 1.6.3 encoded each half of a surrogate pair separately, so such UIDs hash differently and may be assigned a different variant after upgrading. UIDs made only of ASCII or Basic Multilingual Plane characters are unaffected.
- If the publish during `close()` fails and the events are restored, the context stays open so that `close()` can be called again to retry, and the returned future fails. 1.6.3 marked the context closed in that case.
- An audience filter that fails to evaluate, including one nested deeply enough to overflow the stack, is treated as a mismatch instead of throwing from `getTreatment`. With `audienceStrict`, the unit therefore gets variant 0.

### Compatibility

- Read methods retain the `IllegalStateException` lifecycle behavior of the released 1.6.3 SDK. Custom-field reads continue to work after a context is ready, including while it is closing and after it has closed.
- Event loggers may wait on the matching readiness, refresh, or close future from `handleEvent`. Those futures complete before the associated lifecycle event is logged, as in 1.6.3.
- `IllegalStateException` messages retain the 1.6.3 wording: `ABSmartly Context is not yet ready`, `ABSmartly Context is closing`, and `ABSmartly Context is closed`.
