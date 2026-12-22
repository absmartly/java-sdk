# Migrating from 1.x to 2.0

2.0 reshapes the API; apart from the exceptions below, it does not change what the SDK decides or sends. Hashing,
assignment, audiences, assignment rules, holdouts, switchbacks, exposures, goals and the wire format are the 1.x
behaviour. The exceptions are custom objects in attribute and goal values (see [Custom
objects](#units-attributes-overrides-custom-assignments)), and a list or map attribute in an audience condition, which
now matches an equal list or object whatever its `List` or `Map` class. Audiences and assignment rules also see every
attribute, from a `Map` or an object, as its published JSON, so a `BigDecimal` compares as a double and a `Date` as its
epoch milliseconds. Switchback cluster paths have no depth limit: an attribute with maps, lists or arrays nested deeper
than 64 levels, which had no cluster in 1.x, is now served and exposed (see the [CHANGELOG](CHANGELOG.md)). There is no
compatibility shim: this guide maps every 1.x API to its 2.0 form.

**Requirements.** Java 11 or later (1.x: Java 8, or Java 6 with `core-api-java6`). Android: API 24+ with core library
desugaring and your own `Transport` (or use kotlin-sdk/android-sdk). `core-api-java6` has no 2.x release: stay on 1.x
(see [SUPPORT.md](SUPPORT.md)) if you need Java 6/7.

**Dependencies.** Update `com.absmartly.sdk:core-api` to `2.0.0`. It no longer brings Apache HttpClient, Jackson,
jsr305 or findbugs-annotations onto your classpath (Jackson is shaded inside the jar). If your code used any of them
through the SDK's transitive dependencies, declare them yourself. SLF4J moves to 2.x (`slf4j-api` 2.0); use an SLF4J 2
provider (logback 1.3+, log4j-slf4j2-impl, slf4j-simple 2). `org.jspecify:jspecify` (annotations only) is a new
dependency.

**Gradle.** 2.0.0 is published without Gradle module metadata (the `.module` file 1.x had), so Gradle resolves it from
the POM. The usual `implementation 'com.absmartly.sdk:core-api:2.0.0'` works as before, with two differences: Gradle
does not reject a project that targets a Java version below 11, which then fails at run time, and the `core-api-brotli`
capability no longer exists. If your build requested it, add `org.brotli:dec` instead.

**R8/ProGuard (Android).** The jar carries its own consumer rules (`META-INF/proguard/absmartly-core-api.pro`), which
R8 (the Android Gradle plugin) applies automatically; with standalone ProGuard, `-include` that file. Remove any 1.x
rules for `com.fasterxml.jackson.**` or `com.absmartly.sdk.json.**` from your app: Jackson is relocated and the JSON
models moved, so those rules no longer match anything. Keep the fields of your own classes that you read with
`variable(key, Class, default)`, as for any reflective JSON mapping.

## Quick reference

### Creating the SDK

| 1.x | 2.0 |
|---|---|
| `ABSmartly.builder().endpoint(String)...build()` | `ABsmartlyClient.builder().endpoint(URI)...build()`; a missing setting throws `IllegalArgumentException` with `Missing Endpoint configuration` (and `APIKey`, `Application`, `Environment`), where `ABSmartly.builder()` said `endpoint is required` |
| `ABSmartly.Builder.eventLogger(logger)` | `ABsmartlyClient.Builder.eventListener(listener)` is not offered: call `client.onEvent(listener)` after `build()` (see [Events](#events)) |
| `Client.getApplication()` / `getEnvironment()` (on the 1.x `Client` you built) | `client.application()` / `client.environment()` |
| `ClientConfig.create().setEndpoint(e).setAPIKey(k).setApplication(a).setEnvironment(env)` | `ABsmartlyClient.builder().endpoint(URI.create(e)).apiKey(k).application(a).environment(env)` |
| `ClientConfig.setApplicationVersion(v)` | `Builder.applicationVersion(v)` |
| `ClientConfig.createFromProperties(props, prefix)` | removed: read the properties yourself and call the builder |
| `ClientConfig.setExecutor(e)` | `Builder.executor(e)` |
| `ClientConfig.setContextDataDeserializer`, `setContextEventSerializer` | removed (JSON is internal) |
| `Client.create(config)`, `Client.create(config, httpClient)` | removed: the client is built by `ABsmartlyClient.builder()`; pass `transport(...)` for a custom HTTP stack |
| `ABSmartlyConfig.create().setClient(client)` / `ABSmartly.create(config)` | `ABsmartlyClient.builder()...build()` |
| `ABSmartlyConfig.setScheduler(s)` | `Builder.scheduler(s)` |
| `ABSmartlyConfig.setContextEventLogger(logger)` | `client.onEvent(listener)` (see [Events](#events)) |
| `ABSmartlyConfig.setContextDataProvider`, `setContextEventHandler` | removed: implement `Transport` to change where requests go |
| `ABSmartlyConfig.setVariableParser`, `setAudienceDeserializer` | removed (internal) |
| `HTTPClient`, `DefaultHTTPClient`, `DefaultHTTPClientConfig` | `Transport`, `JdkHttpTransport`, `JdkHttpTransport.builder()` |
| `DefaultHTTPClientConfig.setConnectTimeout(ms)` | `JdkHttpTransport.builder().connectTimeout(Duration)` |
| `DefaultHTTPClientConfig.setMaxRetries(n)` / `setRetryInterval(ms)` | `.maxRetries(n)` / `.retryInterval(Duration)` |
| `DefaultHTTPClientConfig.setHTTPVersionPolicy(p)` | `.httpVersion(HttpClient.Version)` |
| `DefaultHTTPClientConfig.setConnectionKeepAlive`, `setConnectionRequestTimeout`, `setSecurityProvider` | removed (the JDK client manages its pool; configure TLS through the JDK) |
| retry on 502/503, dropped connections and connect timeouts, no retry on refused connections | unchanged in `JdkHttpTransport`; the JDK client also retries a GET once on its own after a connection reset, and an exhausted connect timeout raises `RequestTimeoutException` |
| redirects followed to any host | followed only within the same scheme, host and port, so the API key never reaches another host; a redirect elsewhere fails the request with `HttpStatusException` (3xx) |
| (none) | `JdkHttpTransport.builder().requestTimeout(Duration)` |
| `sdk.close()` throws `IOException` | `client.close()` throws nothing |

Before:
```java
ABSmartly sdk = ABSmartly.create(ABSmartlyConfig.create()
        .setClient(Client.create(ClientConfig.create()
                .setEndpoint("https://acme.absmartly.io/v1")
                .setAPIKey(apiKey)
                .setApplication("website")
                .setEnvironment("production"))));
```
After:
```java
ABsmartlyClient client = ABsmartlyClient.builder()
        .endpoint(URI.create("https://acme.absmartly.io/v1"))
        .apiKey(apiKey)
        .application("website")
        .environment("production")
        .build();
```

### Creating a context

| 1.x | 2.0 |
|---|---|
| `ContextConfig.create()` | `ContextOptions.builder()` (immutable once built) |
| `.setUnit(t, uid)` / `.setUnits(map)` | `.unit(t, uid)` / `.units(map)` |
| `.setAttribute(n, v)` / `.setAttributes(map)` | `.attribute(n, v)` / `.attributes(map)` |
| `.setOverride(e, v)` / `.setOverrides(map)` | `.override(e, v)` / `.overrides(map)` |
| `.setCustomAssignment(e, v)` / `.setCustomAssignments(map)` | `.customAssignment(e, v)` / `.customAssignments(map)` |
| `.setPublishDelay(long ms)` (-1 off) | `.publishDelay(Duration)` (negative off) |
| `.setRefreshInterval(long ms)` (0 or negative off) | `.refreshInterval(Duration)` (zero off; a negative duration throws `IllegalArgumentException`) |
| `.setIncludeSystemAttributes(b)` | `.includeSystemAttributes(b)` |
| `.setEventLogger(logger)` | `.eventListener(listener)` |
| `config.getUnit(...)`, `getAttributes()`... | `options.units()`, `options.attributes()`... |
| `sdk.createContext(config).waitUntilReady()` | `client.context(options)` (throws `ContextLoadException` on failure) |
| `sdk.createContext(config).waitUntilReadyAsync()` | `client.contextAsync(options)` |
| `sdk.createContext(config)` (not awaited) | `client.newContext(options)` |
| `context.waitUntilReady()` | `context.ready()` (throws `ContextLoadException` on failure) |
| `context.waitUntilReadyAsync()` | `context.readyAsync()` |
| `sdk.getContextData()` (`CompletableFuture<json.ContextData>`) | `client.contextDataAsync()` / `client.contextData()` (opaque `ContextData`) |
| `sdk.createContextWith(config, data)` | `client.context(options, data)` |
| `Context.create(clock, config, ...)` (public) | removed: create contexts through the client |

Before:
```java
Context context = sdk.createContext(ContextConfig.create()
        .setUnit("session_id", sessionId)
        .setAttribute("plan", "pro")).waitUntilReady();
if (context.isFailed()) {
    log.warn("ABsmartly failed", context.readyError());
}
```
After:
```java
try (Context context = client.context(ContextOptions.builder()
        .unit("session_id", sessionId)
        .attribute("plan", "pro")
        .build())) {
    // ...
} catch (ContextLoadException e) {
    log.warn("ABsmartly failed", e.getCause());
}
```
To keep the 1.x "a failed context still works" flow, use `newContext(options)` and check `state()`:
```java
Context context = client.newContext(options);
context.readyAsync().exceptionally(e -> null).join();
if (context.state() == ContextState.FAILED) {
    log.warn("ABsmartly failed", context.failure());
}
```

### Context state

| 1.x | 2.0 |
|---|---|
| `isReady()` | `state() == READY` (or `CLOSING`/`CLOSED` after it was ready) |
| `isFailed()` | `state() == FAILED`, or `failure() != null` |
| `isClosing()` / `isFinalizing()` | `state() == CLOSING` |
| `isClosed()` / `isFinalized()` | `state() == CLOSED` |
| `readyError()` | `failure()` |

### Treatments and variables

| 1.x | 2.0 |
|---|---|
| `getTreatment(e)` | `treatment(e)` |
| `peekTreatment(e)` | `peekTreatment(e)` |
| `(String) getVariableValue(k, "blue")` | `variable(k, "blue")` (typed by the default) |
| `getVariableValue(k, null)` then map a `Map` | `variable(k, MyType.class, defaultValue)` |
| `getVariableValue(k, d)` (untyped) | `variableValue(k, d)` |
| `peekVariableValue(k, d)` | `peekVariableValue(k, d)`, or typed `peekVariable(k, d)` / `peekVariable(k, MyType.class, d)` |
| `getVariableKeys()` | `variableKeys()` |
| `getExperiments()` (`String[]`) | `experiments()` (`List<String>`) |
| `getCustomFieldKeys()` (`String[]`) | `customFieldKeys()` (`List<String>`, sorted) |
| `getCustomFieldValue(e, k)` | `customFieldValue(e, k)` |
| `getCustomFieldValueType(e, k)` (`Object`) | `customFieldType(e, k)` (`String`) |
| `getData()` (`json.ContextData`) | `data()` (opaque `ContextData`) |

Before:
```java
String color = (String) context.getVariableValue("button.color", "blue");
Number limit = (Number) context.getVariableValue("cart.limit", 10);
```
After:
```java
String color = context.variable("button.color", "blue");
int limit = context.variable("cart.limit", 10);
```
Behaviour note: 1.x returned the raw value even when it was not the type you cast to (and your cast threw). 2.0
returns the default and logs when the value cannot be read as the requested type. `variableValue` keeps the 1.x
behaviour.

### Units, attributes, overrides, custom assignments

| 1.x | 2.0 |
|---|---|
| `setUnit(t, uid)` / `setUnits(map)` | same, and they return the context for chaining |
| `getUnit(t)` | `unit(t)` |
| `getUnitValue(t)` | `unitValue(t)` |
| `getUnits()` | `units()` (unmodifiable) |
| `getUnitValues()` | `unitValues()` (unmodifiable) |
| `setAttribute(n, v)` / `setAttributes(map)` | same, returning the context (`setAttributes` takes `Map<String, ?>`, or any object whose properties become attributes); all attribute values are captured as JSON when set (see below) |
| `getAttribute(n)` | `attribute(n)` |
| `getAttributes()` | `attributes()` (unmodifiable) |
| `setOverride(e, v)` / `setOverrides(map)` | same, returning the context |
| `getOverride(e)` | `override(e)` |
| (none) | `overrides()`, `clearOverride(e)` |
| `setCustomAssignment(e, v)` / `setCustomAssignments(map)` | same, returning the context |
| `getCustomAssignment(e)` | `customAssignment(e)` |
| (none) | `customAssignments()`, `clearCustomAssignment(e)` |

**Custom objects as attribute or goal values.** Jackson is shaded inside the SDK, so it no longer sees your Jackson
annotations or `JsonNode` types. A POJO is published from its bean properties (`@JsonProperty` renames and
`@JsonIgnore` exclusions are not applied, so an ignored field is sent), an annotated enum sends its constant name, and
a `JsonNode` sends its bean properties instead of its JSON. Convert such values before passing them:

Before:
```java
context.setAttribute("plan", planObject);          // relied on @JsonProperty/@JsonIgnore
context.setAttribute("profile", objectNode);       // a Jackson JsonNode
```
After:
```java
context.setAttribute("plan", mapper.convertValue(planObject, Map.class));
context.setAttribute("profile", mapper.convertValue(objectNode, Map.class));
```

Strings, numbers, booleans, maps, lists, sets, arrays, `BigDecimal`, `UUID` and `Path` publish as in 1.x.

Attribute setters, including those on `ContextOptions.Builder`, capture the wire JSON once. Targeting, switchback
cluster lookup and publishing reuse it. Set the attribute again to apply a later mutation. An iterator is advanced at
set time, and its captured elements are sent on the first and later publishes. Accessors return the captured JSON
values rather than the original Java objects. An attribute value without a JSON encoding throws
`IllegalArgumentException` when set. Goal properties are not affected by this attribute change.

### Goals, publish, refresh, close

| 1.x | 2.0 |
|---|---|
| `track(goal, Map<String, Object>)` | `track(goal, Map<String, ?>)`, `track(goal, Object)` (a POJO or record, published as the equivalent map), or `track(goal)` |
| `publish()` / `publishAsync()` | same |
| `refresh()` / `refreshAsync()` | same |
| `close()` / `closeAsync()` | same |
| `finalizeAsync()` (deprecated) | `closeAsync()` |
| `getPendingCount()` | `pendingEventCount()` |

The blocking `publish()`, `refresh()` and `close()` now throw the failure itself (for example `HttpStatusException`)
instead of a `CompletionException` wrapping it.

### Events

`ContextEventLogger` (one callback with an `EventType` and an untyped `Object`) becomes typed events. Listeners
(`onEvent`) keep the 1.x timing: they are called synchronously, on the thread that raised the event, and READY,
REFRESH, ERROR and CLOSE after their future completes. Streams (`events()`) are new: best effort, asynchronous, and a
subscriber gets only the events raised after it subscribes. `close()` called from a listener or a subscriber starts
the close and returns without waiting for it.

| 1.x `EventType` | 1.x `data` | 2.0 event | 2.0 payload |
|---|---|---|---|
| `Ready` | `json.ContextData` | `ReadyEvent` | `data()` (`ContextData`) |
| `Refresh` | `json.ContextData` | `RefreshEvent` | `data()` |
| `Exposure` | `json.Exposure` | `ExposureEvent` | `exposure()` (`Exposure`: `name()`, `variant()`...) |
| `Goal` | `json.GoalAchievement` | `GoalEvent` | `goal()` (`Goal`: `name()`, `properties()`...) |
| `Publish` | `json.PublishEvent` | `PublishEvent` | `exposures()`, `goals()`, `toJson()` |
| `Close` | `null` | `CloseEvent` | |
| `Error` | `Throwable` | `ErrorEvent` | `cause()` |

Before:
```java
ABSmartlyConfig.create().setContextEventLogger((context, type, data) -> {
    if (type == ContextEventLogger.EventType.Exposure) {
        Exposure exposure = (Exposure) data;
        analytics.track(exposure.name, exposure.variant);
    }
});
```
After:
```java
client.onEvent(event -> {
    if (event.type() == ContextEvent.Type.EXPOSURE) {
        Exposure exposure = ((ExposureEvent) event).exposure();
        analytics.track(exposure.name(), exposure.variant());
    }
});
```
Also new: `context.onEvent(listener)` for one context, and `client.events()` / `context.events()` as a
`java.util.concurrent.Flow.Publisher<ContextEvent>`. Unlike 1.x, an exception thrown by a listener is logged and
ignored instead of propagating into `getTreatment()`/`track()`.

### Exceptions

| 1.x | 2.0 |
|---|---|
| `IllegalStateException("ABSmartly Context is not yet ready")` | `ContextNotReadyException` ("ABsmartly Context is not yet ready") |
| `IllegalStateException("ABSmartly Context is closing/closed")` | `ContextClosedException` ("ABsmartly Context is closing/closed") |
| `IllegalStateException("ABSmartly instance is closed")` | `ContextClosedException("ABsmartlyClient is closed")` |
| `IllegalArgumentException("Unit '...' UID already set.")` | `UnitAlreadySetException` (same message, `unitType()`) |
| `IllegalArgumentException` for a blank UID or bad config | unchanged |
| `Exception(statusMessage)` in a `CompletionException` | `HttpStatusException` (`statusCode()`) |
| `IllegalStateException("Empty response body...")`, `"Failed to deserialize..."` | `DecodingException` |
| raw I/O exception | `TransportException` (cause kept), `RequestTimeoutException` |
| a failed load: no exception, `isFailed()` | `ContextLoadException` from `context()`/`ready()`; `state() == FAILED` |

All of them extend the unchecked `ABsmartlyException`.

### JSON model types

`com.absmartly.sdk.json.*` (`ContextData`, `Experiment`, `Exposure`, `GoalAchievement`, `PublishEvent`...) and
`com.absmartly.sdk.jsonexpr.*` are now internal (`com.absmartly.sdk.internal...`) and may change without notice. Use
the public `ContextData` (with `toJson()`/`fromJson()`), `Exposure` and `Goal` instead.

### Removed with no replacement

`DefaultContextDataProvider`, `DefaultContextEventHandler`, `DefaultContextDataDeserializer`,
`DefaultContextEventSerializer`, `DefaultVariableParser`, `DefaultAudienceDeserializer`, `HTTPClient.Response` (use
`Transport.Response`), `Client.getAgent()`, `getAgentName()`, `getAgentVersion()` (the `X-Agent` header is unchanged),
`Context.isFinalized()`/`isFinalizing()`/`finalizeAsync()` (deprecated in 1.x), `HTTPVersionPolicy`,
`DefaultHTTPClientRetryStrategy`, `ContextEventSerializer`, `ContextDataDeserializer`, `VariableParser`,
`AudienceDeserializer`, `AudienceMatcher` and the `com.absmartly.sdk.java.*` backports.
