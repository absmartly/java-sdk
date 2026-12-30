# ABsmartly Java SDK

> **Using 1.x?** This branch is the 2.x line, with a new API. The 1.x line (`ABSmartly`, `ContextConfig`,
> `core-api-java6`) is maintained on the [`release/1.x`](https://github.com/absmartly/java-sdk/tree/release/1.x)
> branch; see [SUPPORT.md](SUPPORT.md) for how long it gets fixes and [MIGRATING.md](MIGRATING.md) to upgrade.

## Compatibility

| Platform | Supported |
|---|---|
| Java | 11 and later (tested on 11, 21 and 25) |
| Android | API level 24 and later with [core library desugaring](https://developer.android.com/studio/write/java8-support#library-desugaring), through a [`Transport`](#http-transport) you supply (Android has no `java.net.http`). The [kotlin-sdk](https://github.com/absmartly/kotlin-sdk) and [android-sdk](https://github.com/absmartly/android-sdk) do this for you. |
| Kotlin | Every public type carries [JSpecify](https://jspecify.dev) nullability, so Kotlin sees `String` and `String?`, not platform types. |

The only runtime dependencies are `org.slf4j:slf4j-api` (logging; bring any SLF4J 2 provider) and
`org.jspecify:jspecify` (annotations only). Jackson is shaded and relocated inside the jar, so it never conflicts with
your own Jackson version.

## Installation

#### Gradle

```groovy
dependencies {
    implementation 'com.absmartly.sdk:core-api:2.0.0'
}
```

#### Maven

```xml
<dependency>
    <groupId>com.absmartly.sdk</groupId>
    <artifactId>core-api</artifactId>
    <version>2.0.0</version>
</dependency>
```

## Getting Started

### Creating the client

Create one `ABsmartlyClient` per application and share it: it is thread-safe and holds the HTTP connection pool.
Close it on shutdown.

```java
import com.absmartly.sdk.ABsmartlyClient;

ABsmartlyClient client = ABsmartlyClient.builder()
    .endpoint(URI.create("https://your-company.absmartly.io/v1"))
    .apiKey(System.getenv("ABSMARTLY_API_KEY"))
    .application("website")
    .environment("production")
    .build();
```

| Builder method | Required | Description |
|---|---|---|
| `endpoint(URI)` | yes | Your collector endpoint, `http` or `https` (`http` logs a warning: the API key travels in plaintext). |
| `apiKey(String)` | yes | The SDK API key. |
| `application(String)` | yes | The application name, as configured in ABsmartly. |
| `environment(String)` | yes | The environment name, as configured in ABsmartly. |
| `applicationVersion(String or long)` | no | Sent as the `X-Application-Version` header when it is a whole number of at most 18 digits, otherwise as `0`. |
| `transport(Transport)` | no | The HTTP stack; defaults to `JdkHttpTransport`. See [HTTP transport](#http-transport). |
| `executor(Executor)` | no | Runs the SDK's asynchronous work (decoding responses, the event streams). The default transport has its own execution path (`JdkHttpTransport.builder().executor(...)`), so blocking on this executor, for example closing a context inside one of its stages, cannot starve the transport. Defaults to a pool of daemon threads. |
| `scheduler(ScheduledExecutorService)` | no | Runs automatic publishing and refreshing. Defaults to one daemon thread, shut down with the client; a scheduler you supply is left running. |

### Creating a context

A `Context` is one user's (or request's) view of the experiments. Create it with the user's units, use it, and
close it to publish what is pending. `Context` is `AutoCloseable`.

```java
try (Context context = client.context(ContextOptions.builder()
        .unit("session_id", "5ebf06d8cb5d8137290c4abb64155584fbdb64d8")
        .unit("user_id", 123456)
        .build())) {
    int variant = context.treatment("exp_checkout");
}
```

`client.context(options)` blocks until the experiment data is loaded and throws `ContextLoadException` if it cannot
be fetched. The other ways to create one:

```java
// Asynchronously: completes when ready, or fails with ContextLoadException
CompletableFuture<Context> future = client.contextAsync(ContextOptions.units(Map.of("session_id", sessionId)));

// Without waiting: state() is LOADING until it loads
Context context = client.newContext(options);
context.ready();          // or context.readyAsync()

// From data fetched earlier: no request, ready immediately
ContextData data = client.contextData();
Context fromData = client.context(options, data);
```

`ContextData` also has `toJson()` and `ContextData.fromJson(String)`, for example to hand the data from a server to
a client-side context.

#### Context options

| `ContextOptions.Builder` method | Default | Description |
|---|---|---|
| `unit(type, String or Number)`, `units(Map)` | none | The units to assign experiments to. A numeric UID is hashed and published in its canonical string form. |
| `attribute(name, value)`, `attributes(Map)` | none | Attributes for audiences and assignment rules. |
| `override(experiment, variant)`, `overrides(Map)` | none | Forces variants, for QA. |
| `customAssignment(experiment, variant)`, `customAssignments(Map)` | none | Variants you assign by your own logic. |
| `publishDelay(Duration)` | 100 ms | How long after the first queued event the context publishes on its own. Negative turns automatic publishing off. |
| `refreshInterval(Duration)` | 0 (never) | How often the context fetches fresh experiment data in the background. |
| `includeSystemAttributes(boolean)` | false | Adds `sdk_name` and `sdk_version` to every publish. See [System attributes](#system-attributes). |
| `eventListener(EventListener)` | none | A listener attached before loading starts, so it also sees the load's `ReadyEvent` or `ErrorEvent`. |

### Context state

`context.state()` returns a `ContextState`:

| State | Meaning |
|---|---|
| `LOADING` | The data is being fetched. Reads throw `ContextNotReadyException`. |
| `READY` | Reads and writes work. |
| `FAILED` | The data could not be loaded; `context.failure()` says why. The context still works with no experiments: every treatment is 0 and every variable its default, and events tracked in this state never reach the collector. |
| `CLOSING` | `close()` is publishing the pending events. Writes throw `ContextClosedException`. |
| `CLOSED` | Closed. Writes throw `ContextClosedException`. |

### Refreshing the context

```java
context.refresh();                    // or refreshAsync()
```

Or set `refreshInterval(Duration.ofHours(4))` on the options for long-lived contexts (Android activities, desktop
apps). A context whose initial load failed is not refreshed.

### Setting extra units

```java
context.setUnit("db_user_id", "1000013");
```

A unit's UID cannot change once set: setting a different one throws `UnitAlreadySetException`, and a blank UID throws
`IllegalArgumentException`.

## Basic Usage

### Selecting a treatment

```java
if (context.treatment("exp_test_experiment") == 0) {
    // user is in control group (variant 0)
} else {
    // user is in treatment group
}
```

`treatment` queues an exposure the first time it is called for an experiment. Not running and unknown experiments
return 0.

### Treatment variables

`variable` returns the value of a variable from the experiment that assigns it, typed by the default value:

```java
String color = context.variable("button.color", "blue");
int limit = context.variable("cart.limit", 10);
boolean modal = context.variable("show-modal", false);
```

When no running experiment assigns the key, or the value cannot be read as the requested type (for example `"red"`
for an `Integer` default), you get the default (a type mismatch is logged). A typed numeric read uses the number
exactly as written in the config: it converts to an integer type only when that number is a whole number in range
(so `1.0000000000000001` is not an `int`), and to `Double`/`Float` as the nearest value, never infinite, NaN or
underflowing to zero. A whole-number JSON value (written without a decimal point or exponent, like an ID) converts to
`Double`/`Float` only when it is exact. A JSON object variable maps to your own class:

```java
public class Checkout {
    public String layout;
    public int steps;
}

Checkout checkout = context.variable("checkout", Checkout.class, Checkout.DEFAULT);
```

With R8 or ProGuard, keep such classes' fields (`-keep class com.example.Checkout { *; }`): they are filled
reflectively, so a stripped field silently reads as the default. The SDK's own rules ship in the jar.

`variableValue(key, default)` returns the raw JSON value (`String`, `Number`, `Boolean`, `Map`, `List` or `null`).
`variableKeys()` lists every variable key with the experiments that define it.

### Peeking without exposure

`peekTreatment`, `peekVariable` and `peekVariableValue` return the same values without queuing an exposure:

```java
int variant = context.peekTreatment("exp_test_experiment");
String color = context.peekVariable("button.color", "blue");
```

### Overriding treatment variants

During development it is useful to force a variant. Overridden exposures are flagged so they are excluded from
analysis.

```java
context.setOverride("exp_test_experiment", 1);
context.setOverrides(Map.of("exp_another", 0, "exp_third", 2));
context.clearOverride("exp_third");
Map<String, Integer> overrides = context.overrides();
```

## Advanced

### Context attributes

```java
context.setAttribute("user_agent", userAgent);
context.setAttributes(Map.of("customer_age", "new_customer", "plan", "pro"));
context.setAttributes(profile);                     // any object: each JSON property becomes an attribute
Object plan = context.attribute("plan");

// The setters return the context, so they chain:
context.setUnit("user_id", userId).setAttribute("plan", "pro").setOverride("exp_test", 1);
Map<String, Object> attributes = context.attributes();
```

Java SDK 2.0 captures an attribute's JSON when you set it, including initial attributes set on the options builder.
Targeting, switchback cluster lookup and every publish use that capture. If you change a value in place, set that
attribute again to apply the change. Setting an iterator consumes its remaining elements once; the first and later
publishes send the captured elements. `attribute()` and `attributes()` return the captured JSON values (for example,
a date as epoch milliseconds and an array as an unmodifiable list). A value that cannot be captured as JSON is
rejected with `IllegalArgumentException` at set time.

### System attributes

The configured `application` and `environment` names are always available to audience filters and assignment-rule
conditions. An attribute you set with the same name takes precedence, even one set after the context is created.
These names are not real attributes: they are not published (the collector adds them to every event) and
`attributes()` does not return them. `app_version` is not supplied to targeting; set an `app_version` attribute
yourself to target on it.

With `includeSystemAttributes(true)` the context also adds `sdk_name` and `sdk_version` to the attributes of every
publish, stamped with the time of the earliest event in the publish. One you have set yourself is sent only as your
value.

### Assignment rules

Experiments can define assignment rules on the Web Console. They are evaluated in order, and the first matching rule
decides the variant, taking precedence over holdout suppression, audience targeting, traffic allocation and custom
assignments. Holdouts are still evaluated and still record their own exposures.

- An `assign` rule gives a fixed variant.
- A `split` rule randomizes the unit over its own percentages, e.g. `20/30/50`. While the experiment's unit is missing,
  a split rule gives the full-on variant (0 for an experiment that is not full-on); once the unit is set, the
  variant is re-randomized, unless it was already exposed.

If the first matching rule's variant is out of range, or its split does not have one percentage per variant, it is
ignored and normal assignment applies; later rules are not tried. A rule scoped to environments matches only the
client's environment (case-sensitive). Rule-assigned exposures are flagged `ruleOverride`. `setOverride()` still takes
precedence over every rule. Conditions can compare versions with `semver_eq`, `semver_gt`, `semver_gte`, `semver_lt`
and `semver_lte`.

### Holdouts

Experiments covered by a holdout are suppressed for the units it holds out: they get the control variant and record
no exposure of their own, while the holdout records the membership. No API is needed.

### Switchback experiments

Switchback experiments need no new API: `treatment`, `peekTreatment` and the variable methods return the variant
for the current time period, and the SDK emits one exposure per period. Set the linked units and the attribute that
holds the cluster:

```java
context.setUnit("store_id", "store-0042");
context.setAttribute("store", Map.of("region", "lisbon"));
int variant = context.treatment("exp_switchback_pricing");
```

See [SWITCHBACK.md](SWITCHBACK.md) for the serving rules.

### Tracking goals

```java
context.track("payment", Map.of("item_count", 1, "total_amount", 1999.99));
context.track("signup");

// Any object of your own: a POJO, or on Java 16+ a record. It is published as exactly the JSON the equivalent Map gives.
record Payment(int item_count, double total_amount) {}
context.track("payment", new Payment(1, 1999.99));
```

Properties must map to a JSON object: a String, number or list throws `IllegalArgumentException`.

### Publishing pending events

Events are published automatically `publishDelay` after the first one is queued. To publish now:

```java
context.publish();                // or publishAsync()
int pending = context.pendingEventCount();
```

The SDK sends large queues as sequential requests. It targets 9 MiB of UTF-8 JSON per request and budgets
9,000 messages, counting each event once per unit. A single event can use the full 10 MiB body limit.
If the collector replies with HTTP 413, the SDK tries smaller batches. It keeps an event that cannot fit
on its own pending, reports a failed publish and lets other events through. Later publishes favour new and untried events.
If these also exceed a local or remote size limit, the next publish reserves a turn for a previously rejected event.
This can change delivery order.
Two consecutive single-event size failures stop that publish attempt, including local encoding limits.
After the first remote 413 the SDK makes at most 32 more batch attempts per publish. If any events remain,
the publish fails. Several publishes may be needed to reach all deliverable events. Interrupted retries resume
with the remaining deferred events.

With the built-in publisher, concurrent calls share one follow-up request sequence for new events.
If the initial context load fails, a publish already in progress and its previously requested follow-up can
finish. A publish-error callback can request a retry of earlier events. Events tracked after the load failure
still count as pending until a flush, but never reach the collector.
If a timer fires during a publish that fails, new events get one more automatic attempt after the publish delay.
The default JDK transport limits each PUT attempt to 30 seconds. Set `requestTimeout` to override it.
Close waits for an active publish. If it fails, close also fails and leaves the
context open for another attempt. Calling `publish()` from a publish or publish-error listener starts
the operation without waiting on the listener itself. Use the async form to observe completion.

Limit retries requested by an error callback. Each failed retry can invoke the callback again.
Inside a publish or publish-error callback, do not block on a publish or close future. It may need
that callback to return before it can complete.

Each accepted request emits its own publish event. If a later request fails, only rejected and unsent events
return to the queue ahead of newly tracked events. Retry by publishing again. A timeout after the collector
accepted a request can still cause duplicates. The queue lives in memory and can grow during a prolonged outage.

A failed publish throws `ABsmartlyException` or completes the returned future exceptionally.

### Closing

`close()` (or `closeAsync()`) publishes the pending events and seals the context: methods that would queue an event
then throw `ContextClosedException`. Use try-with-resources. `close()` is idempotent; if its publish fails, unconfirmed events
stay queued and the context stays open so you can retry.

### Events

Listen to the events of one context, or of every context of a client:

```java
Subscription subscription = client.onEvent(event -> {
    switch (event.type()) {
    case EXPOSURE:
        Exposure exposure = ((ExposureEvent) event).exposure();
        analytics.track("experiment_viewed", exposure.name(), exposure.variant());
        break;
    case ERROR:
        log.warn("ABsmartly error", ((ErrorEvent) event).cause());
        break;
    default:
    }
});
subscription.close();   // stop listening
```

The SDK targets Java 11, so these examples cast explicitly, as in `((ExposureEvent) event).exposure()`.

| Event | Fired when | Payload |
|---|---|---|
| `ReadyEvent` | the data loaded | `data()` |
| `RefreshEvent` | refreshed data was installed | `data()` |
| `ExposureEvent` | an exposure was queued | `exposure()` |
| `GoalEvent` | a goal was queued | `goal()` |
| `PublishEvent` | events were published | `exposures()`, `goals()`, `toJson()` |
| `CloseEvent` | the context closed | |
| `ErrorEvent` | loading, refreshing or publishing failed | `cause()` |

**Listeners** (`onEvent`) are called synchronously, on the thread that raised the event, as 1.x called its
`ContextEventLogger` and as javascript-sdk calls its event logger: a context's listeners first, then its client's. A
slow listener slows the call that raised the event (`treatment`, `track`, a publish completion...), so keep them fast;
an exception a listener throws is logged and ignored. `ReadyEvent`, `RefreshEvent`, `CloseEvent` and the `ErrorEvent`
of a failed load or refresh reach listeners after the matching future (`readyAsync()`, `refreshAsync()`,
`closeAsync()`) completes and its continuations have run, so a listener may wait on that future.
A failed publish emits one `ErrorEvent` before the publish future completes, including when a timer started it.
Do not wait for the publish future inside that listener.

**Streams** (`client.events()`, `context.events()`) are a best-effort, asynchronous
`java.util.concurrent.Flow.Publisher<ContextEvent>`, delivered on the client's executor, or on the SDK's own pool when
that executor refuses a delivery (Android API 30+; use `onEvent` below that):

- a subscriber receives only the events raised after it subscribes;
- a subscriber more than `Flow.defaultBufferSize()` events behind loses the newest ones (logged);
- delivery never runs inside the SDK call that raised the event or closed the stream, even with an inline
  executor such as `Runnable::run`;
- a context's stream ends with its `CloseEvent`: it admits that event and completes before `closeAsync()` completes,
  so nothing a continuation of that future does reaches it;
- when the client closes, its stream admits no new event, from any context, delivers the ones it admitted before,
  then calls `onComplete`.

`close()` and `closeAsync()` never wait for stream delivery, as long as the client's executor does not itself wait
for the tasks it is given (an executor whose `execute()` blocks until the task has run elsewhere makes the caller wait
for it). Called from inside a listener or a subscriber, `close()` starts the close and returns at once (use
`closeAsync()` there to learn the outcome), so closing from a callback cannot deadlock on that close. These no-wait
promises cover event listeners (`onEvent`) and stream subscribers only: called from any other code, including a
continuation of one of the SDK's futures, `close()` waits as usual.

Rules for callbacks (listeners, subscribers, and continuations of the SDK's futures):

- **Do not block waiting for another `close()` caller's future, or for a stream's `onComplete`.** The SDK makes no
  promise that either can make progress while your callback waits, so such a wait may never end. Chain on the future
  (`thenRun`, `whenComplete`) instead of blocking.
- **A receiver registered while an event is being delivered may or may not receive that event.** A listener added
  with `onEvent`, or a subscriber added with `events().subscribe`, from inside a callback is guaranteed only the events
  raised after the callback returns.
- **`client.close()` from a listener or subscriber cancels only the scheduler's delayed tasks.** It does not wait for
  the client's own scheduler, which may be running the callback. From a future's continuation it waits for the
  scheduler as from any other code, so do not call it from a continuation that runs on the scheduler. Automatic
  publishes and refreshes still waiting for their delay are dropped. One whose delay has already expired, queued but
  not yet started, may still run after `close()` returns. To publish nothing more, close the contexts first.

### Errors

Everything the SDK throws for its own failures extends the unchecked `ABsmartlyException`:

| Exception | When |
|---|---|
| `ContextLoadException` | the context data could not be loaded (`getCause()` says why) |
| `ContextNotReadyException` | a read before the data loaded |
| `ContextClosedException` | a write to a closing or closed context, or a call on a closed client |
| `UnitAlreadySetException` | `setUnit` with a different UID for a unit that is already set |
| `HttpStatusException` | the collector answered with a non-2xx status (`statusCode()`) |
| `TransportException` | a request failed without a response; `RequestTimeoutException` when it timed out |
| `DecodingException` | a response could not be decoded |

Invalid arguments throw `IllegalArgumentException`. The blocking methods (`ready`, `publish`, `refresh`, `close`,
`contextData`) throw these directly, never wrapped in `CompletionException`.

### HTTP transport

The default transport is `JdkHttpTransport`, over `java.net.http.HttpClient`. Like the 1.x transport, it retries a
request that gets a 502 or 503, loses its connection or times out connecting, up to 5 times with exponential
back-off. It follows redirects only within the same scheme, host and port, so the API key never reaches another host.
A refused connection is not retried. Tune it, or plug in your own HTTP stack:

```java
ABsmartlyClient client = ABsmartlyClient.builder()
    // ...
    .transport(JdkHttpTransport.builder()
        .connectTimeout(Duration.ofSeconds(3))
        .requestTimeout(Duration.ofSeconds(5))
        .maxRetries(3)
        .retryInterval(Duration.ofMillis(333))
        .build())
    .build();
```

`Transport` is a single method, `CompletableFuture<Response> send(Request)`, so an OkHttp or `HttpURLConnection`
transport (on Android), a proxy, tracing or a test double is a few lines. A transport you supply stays yours: the
client does not close it.

#### Compressed context responses

`JdkHttpTransport` requests the context with `Accept-Encoding: gzip` and decodes gzip responses; this needs nothing
extra. To also accept Brotli (`br`), which is usually smaller, add the optional decoder (MIT licence, about 100 KB, pure
Java, no dependencies). The SDK finds it on the classpath at run time and then sends `Accept-Encoding: gzip, br`:

```groovy
dependencies {
    implementation 'org.brotli:dec:0.1.2'
}
```

A response the SDK cannot decode (for example `br` without `org.brotli:dec`, or `zstd`), that fails to decode or that
would decode to more than 64 MB is returned as received, with a warning in the log. Publishing (`PUT`) asks for no
compression. A `Transport` you supply decides its own `Accept-Encoding` and must hand the SDK the decoded body.

The SDK looks the decoder up by name; the R8/ProGuard rules in the jar keep it, so shrinking needs no extra rule.

### Logging

The SDK logs through SLF4J under `com.absmartly.sdk`. Without an SLF4J provider on the classpath, nothing is logged.

### SDK identification

Every request carries `X-Agent: absmartly-java-sdk/<version>`.

## Platform-Specific Examples

### Spring Boot

```java
@Configuration
public class ABsmartlyConfiguration {
    @Bean(destroyMethod = "close")
    public ABsmartlyClient absmartly(@Value("${absmartly.endpoint}") String endpoint,
            @Value("${absmartly.api-key}") String apiKey,
            @Value("${absmartly.application}") String application,
            @Value("${absmartly.environment}") String environment) {
        return ABsmartlyClient.builder()
            .endpoint(URI.create(endpoint))
            .apiKey(apiKey)
            .application(application)
            .environment(environment)
            .build();
    }
}

@RestController
public class CheckoutController {
    private final ABsmartlyClient absmartly;

    public CheckoutController(ABsmartlyClient absmartly) {
        this.absmartly = absmartly;
    }

    @GetMapping("/checkout")
    public CompletableFuture<String> checkout(@CookieValue("session_id") String sessionId) {
        return absmartly.contextAsync(ContextOptions.units(Map.of("session_id", sessionId)))
            .thenApply(context -> {
                try (context) {
                    return context.treatment("exp_checkout") == 1 ? "checkout-v2" : "checkout";
                }
            });
    }
}
```

To serve many requests from one fetch, cache `client.contextData()` and refresh it periodically, then create each
request's context with `client.context(options, data)`.

### Android

Use the [android-sdk](https://github.com/absmartly/android-sdk), which builds on this core through the
[kotlin-sdk](https://github.com/absmartly/kotlin-sdk). To use the core directly, enable core library desugaring
and pass a `Transport` built on OkHttp or `HttpURLConnection`: the default transport needs `java.net.http`, which
Android does not have, and is never loaded when you supply your own.

## About ABsmartly

**ABsmartly** is the leading provider of state-of-the-art, on-premises, full-stack experimentation platforms for
engineering and product teams that want to confidently deploy features as fast as they can develop them.

### Have a look at our growing list of clients and SDKs:
- [Java SDK](https://www.github.com/absmartly/java-sdk) (this package)
- [Kotlin SDK](https://www.github.com/absmartly/kotlin-sdk)
- [Android SDK](https://www.github.com/absmartly/android-sdk)
- [JavaScript SDK](https://www.github.com/absmartly/javascript-sdk)
- [PHP SDK](https://www.github.com/absmartly/php-sdk)
- [Swift SDK](https://www.github.com/absmartly/swift-sdk)
- [Vue2 SDK](https://www.github.com/absmartly/vue2-sdk)
- [Vue3 SDK](https://www.github.com/absmartly/vue3-sdk)
- [React SDK](https://www.github.com/absmartly/react-sdk)
- [Python3 SDK](https://www.github.com/absmartly/python3-sdk)
- [Go SDK](https://www.github.com/absmartly/go-sdk)
- [Ruby SDK](https://www.github.com/absmartly/ruby-sdk)
- [.NET SDK](https://www.github.com/absmartly/dotnet-sdk)
- [Dart SDK](https://www.github.com/absmartly/dart-sdk)
- [Flutter SDK](https://www.github.com/absmartly/flutter-sdk)
