# Changelog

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
