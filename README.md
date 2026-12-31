# A/B Smartly SDK

A/B Smartly - Java SDK

## Compatibility

The A/B Smartly Java SDK provides both a blocking and an asynchronous interface. It is published as two artifacts with the same version and the same API, except for the types the asynchronous functions use:

| Artifact                            | Runs on                                    | Asynchronous types                                                                 |
| :---------------------------------- | :----------------------------------------- | :--------------------------------------------------------------------------------- |
| `com.absmartly.sdk:core-api`        | Java 8 and later, Android API level 24+    | `java.util.concurrent.CompletableFuture`, `java.util.function.*`                   |
| `com.absmartly.sdk:core-api-java6`  | Java 6 and later, Android API level 19+    | the [streamsupport backport](https://github.com/stefan-zobel/streamsupport): `java8.util.concurrent.CompletableFuture`, `java8.util.function.*` |

Use `core-api` unless you need Java 6 or 7, or Android below API level 24. Both artifacts provide the same `com.absmartly.sdk` classes, so depend on only one of them.

### Java 24 and later

`core-api` has no restrictions on Java 24 and later.

With `core-api-java6`, the SDK runs on Java 24 and later, but the `CompletableFuture` backport's default async pool does not: it fails with `NoClassDefFoundError: Could not initialize class java8.util.concurrent.TLR`. The SDK never uses that pool. The futures the SDK returns, and the stages you chain on them with `thenApply`, `thenCompose` and the other instance methods, run `*Async` methods without an explicit executor on an SDK-owned pool of daemon threads, so `context.waitUntilReadyAsync().thenApplyAsync(fn)` is safe.

With `core-api-java6`, these cases still use the backport's default pool and must be given an executor on Java 24 and later:
- the static `CompletableFuture.supplyAsync(supplier)` and `CompletableFuture.runAsync(runnable)` calls in your own code;
- futures that you create yourself, including those returned by a custom `HTTPClient`, `ContextDataProvider` or `ContextEventHandler`, and `ABSmartly.getContextData()` when a custom `ContextDataProvider` is configured;
- futures derived through `minimalCompletionStage()` or the static `CompletableFuture.allOf` and `anyOf`, even when they start from an SDK future.

### Android

The A/B Smartly SDK is compatible with Android 4.4 and later (API level 19+). Use `core-api` on API level 24 and later, and `core-api-java6` below API level 24.

The `android.permission.INTERNET` permission is required. To add this permission to your application ensure the following line is present in the `AndroidManifest.xml` file:
```xml
    <uses-permission android:name="android.permission.INTERNET"/>
```

If you target Android 6.0 or earlier, a few extra steps are outlined below for installation and initialization.


## Upgrading to 1.10.2

1.10.2 is a patch release. Applications that use the SDK as documented need no code changes. The default HTTP client now asks for a gzip-compressed context and decodes it, and decodes Brotli when you add the optional `org.brotli:dec` artifact. If your build overrides httpclient5 to 5.6 or later, its own compression handling is now off: a default `get` negotiates only the SDK's codings (gzip, and br with `org.brotli:dec`), and httpclient5's other codings, such as deflate, are no longer requested or decoded. With such an httpclient5, if you call `DefaultHTTPClient.get` yourself with your own `Accept-Encoding`, or call `put` or `post`, the response is now returned as received instead of decoded by httpclient5: decode it yourself if you relied on that. See [Compressed context responses](#compressed-context-responses) and the [changelog](CHANGELOG.md).

## Upgrading to 1.10.1

1.10.1 is a patch release. It removes a per-read cost that 1.7.0 to 1.10.0 added after `setAttribute`; for attributes set with `setAttribute`, assignments and exposures are unchanged and no code change is needed. An application that changes an attribute value in place after setting it (for example a `Map` it keeps and modifies) must call `setAttribute` again to apply the change. See the [changelog](CHANGELOG.md).

## Upgrading to 1.10.0

1.10.0 is backwards compatible with 1.9.0 and needs no code changes. It adds switchback experiments (see [Switchback Experiments](#switchback-experiments)); experiments that are not switchbacks behave exactly as in 1.9.0. If your application receives switchback experiments, their assignments now follow the experiment's schedule instead of 1.9.0's sticky per-unit assignment. See the [changelog](CHANGELOG.md).

## Upgrading to 1.9.0

1.9.0 changes targeting, so assignments for running experiments can change. Audiences and assignment rule conditions always see the configured `application` and `environment` names, whatever `includeSystemAttributes` is set to. The SDK no longer provides `app_version`, so set an `app_version` attribute yourself if you target on it. With `includeSystemAttributes` enabled, a publish now adds only `sdk_name` and `sdk_version`. See [System Attributes](#system-attributes) and the [changelog](CHANGELOG.md).

## Upgrading to 1.8.0

1.8.0 moves the asynchronous API of `core-api` from the streamsupport backport to the JDK. If your code names `java8.util.concurrent.*` or `java8.util.function.*` types from the SDK API, or implements `HTTPClient`, `ContextDataProvider` or `ContextEventHandler`, replace those imports with the `java.util.concurrent` and `java.util.function` types of the same name. If you only use the blocking API, recompile.

On Java 6 or 7, or Android below API level 24, depend on `core-api-java6` instead of `core-api`. It keeps the backport types, so no code changes are needed.

## Upgrading from 1.6.3

The public unit getters remain compatible with 1.6.3: `getUnit` returns a `String` and `getUnits` returns `Map<String, String>`. Unit UIDs may now also be numeric; numeric values are returned by the new `getUnitValue` and `getUnitValues` accessors, while the original getters return their string form.

Context reads retain the 1.6.3 lifecycle behavior. Before ready they throw `"ABSmartly Context is not yet ready"`; while closing and after close they throw `"ABSmartly Context is closing"` and `"ABSmartly Context is closed"`, respectively. Custom-field reads remain available once the context is ready, including while closing and after close.

## Installation

#### Gradle

To install the ABSmartly SDK, place the following in your `build.gradle`. The latest version is 1.10.2; see Maven Central for newer releases.

Java 8 and later, Android API level 24 and later:

```gradle
dependencies {
  implementation 'com.absmartly.sdk:core-api:1.10.2'
}
```

Java 6 and 7, Android below API level 24:

```gradle
dependencies {
  implementation 'com.absmartly.sdk:core-api-java6:1.10.2'
}
```

#### Maven

To install the ABSmartly SDK, place the following in your `pom.xml`. The latest version is 1.10.2; see Maven Central for newer releases.

Java 8 and later:

```xml
<dependency>
    <groupId>com.absmartly.sdk</groupId>
    <artifactId>core-api</artifactId>
    <version>1.10.2</version>
</dependency>
```

Java 6 and 7:

```xml
<dependency>
    <groupId>com.absmartly.sdk</groupId>
    <artifactId>core-api-java6</artifactId>
    <version>1.10.2</version>
</dependency>
```

#### Android 6.0 or earlier
When targeting Android 6.0 or earlier, the default Java Security Provider will not work. Using [Conscrypt](https://github.com/google/conscrypt) is recommended. Follow these [instructions](https://github.com/google/conscrypt/blob/master/README.md) to install it as dependency.

#### Compressed context responses

The default HTTP client requests the context with `Accept-Encoding: gzip` and decodes gzip responses; this needs nothing extra. To also accept Brotli (`br`), which is usually smaller, add the optional decoder. The SDK finds it on the classpath at run time and then sends `Accept-Encoding: gzip, br`:

```gradle
dependencies {
  implementation 'org.brotli:dec:0.1.2'
}
```

```xml
<dependency>
    <groupId>org.brotli</groupId>
    <artifactId>dec</artifactId>
    <version>0.1.2</version>
</dependency>
```

If you shrink your app with ProGuard or R8, keep the decoder, which the SDK looks up by name:
```proguard
-keep class org.brotli.dec.BrotliInputStream { <init>(java.io.InputStream); }
```

#### Proguard rules
ProGuard is a command-line tool that reduces app size by shrinking bytecode and obfuscates the names of classes, fields and methods.
It's an ideal fit for developers working with Java or Kotlin who are primarily interested in an Android optimizer.
If you are using [Proguard](https://github.com/Guardsquare/proguard), you will need to add the following rule to your Proguard configuration file.
This prevent proguard to change data classes used by the SDK and the missing of this rule will result in problems in the serialization/deserialization of the data.
```proguard
-keep public class com.absmartly.sdk.json.** { *; }
```

## Getting Started

Please follow the [installation](#installation) instructions before trying the following code:

### Initialization

This example assumes an Api Key, an Application, and an Environment have been created in the A/B Smartly web console.

#### Quickstart

```java
import com.absmartly.sdk.*;

final ABSmartly sdk = ABSmartly.builder()
    .endpoint("https://your-company.absmartly.io/v1")
    .apiKey(System.getenv("ABSMARTLY_APIKEY"))
    .application("website")
    .environment("production")
    .build();
```

The builder pattern lets you configure the SDK with named parameters, removing the need to configure `ClientConfig` and `ABSmartlyConfig` manually.

#### Alternative: Using Configuration Objects

For use cases where you need full control over the Client and configuration:

```java
final ClientConfig clientConfig = ClientConfig.create()
    .setEndpoint("https://your-company.absmartly.io/v1")
    .setAPIKey("YOUR-API-KEY")
    .setApplication("website")
    .setEnvironment("development");

final Client absmartlyClient = Client.create(clientConfig);

final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create()
    .setClient(absmartlyClient);

final ABSmartly sdk = ABSmartly.create(sdkConfig);
```

**SDK Options**

| Config                  | Type                              | Required? |   Default   | Description                                                                                                                                                                   |
| :---------------------- | :-------------------------------- | :-------: | :---------: | :---------------------------------------------------------------------------------------------------------------------------------------------------------------------------- |
| endpoint                | `String`                          |  &#9989;  | `null`      | The URL to your API endpoint. Most commonly `"https://your-company.absmartly.io/v1"`                                                                                          |
| apiKey                  | `String`                          |  &#9989;  | `null`      | Your API key which can be found on the Web Console.                                                                                                                           |
| environment             | `String`                          |  &#9989;  | `null`      | The environment of the platform where the SDK is installed. Environments are created on the Web Console and should match the available environments in your infrastructure.   |
| application             | `String`                          |  &#9989;  | `null`      | The name of the application where the SDK is installed. Applications are created on the Web Console and should match the applications where your experiments will be running. |
| applicationVersion      | `String` or `long`                |  &#10060; | `null`      | The version of your application, e.g. `"2.4.1"`. Sent as the `X-Application-Version` request header only when it is a whole number of at most 18 digits; anything longer, negative or non-numeric (such as `"2.4.1"`) is sent as `0`. It is not exposed to targeting as `app_version`; set an `app_version` attribute yourself if you want to target on it.              |
| timeout                 | `int`                             |  &#10060; | `3000`      | HTTP connection timeout in milliseconds                                                                                                                                        |
| retries                 | `int`                             |  &#10060; | `5`         | Maximum number of retry attempts for failed HTTP requests                                                                                                                      |
| contextEventLogger      | `ContextEventLogger`              |  &#10060; | `null`      | Callback to handle SDK events (ready, exposure, goal, etc.)                                                                                                                   |
| contextDataProvider     | `ContextDataProvider`             |  &#10060; | auto        | Custom provider for context data (advanced usage)                                                                                                                             |
| contextEventHandler     | `ContextEventHandler`             |  &#10060; | auto        | Custom handler for publishing events (advanced usage)                                                                                                                         |
| variableParser          | `VariableParser`                  |  &#10060; | auto        | Custom parser for experiment variables (advanced usage)                                                                                                                       |
| audienceDeserializer    | `AudienceDeserializer`            |  &#10060; | auto        | Custom deserializer for audience data (advanced usage)                                                                                                                        |
| scheduler               | `ScheduledExecutorService`        |  &#10060; | auto        | Custom scheduler for context refresh (advanced usage)                                                                                                                         |
| httpClient              | `HTTPClient`                      |  &#10060; | auto        | Custom HTTP client implementation (advanced usage)                                                                                                                            |

#### Android 6.0 or earlier
When targeting Android 6.0 or earlier, set the default Java Security Provider for SSL to *Conscrypt* by creating the *Client* instance as follows:

```java
import com.absmartly.sdk.*;
import org.conscrypt.Conscrypt;

    // ...
    final ClientConfig clientConfig = ClientConfig.create()
        .setEndpoint("https://your-company.absmartly.io/v1")
        .setAPIKey("YOUR-API-KEY")
        .setApplication("website")
        .setEnvironment("development");

    final DefaultHTTPClientConfig httpClientConfig = DefaultHTTPClientConfig.create()
        .setSecurityProvider(Conscrypt.newProvider());

    final DefaultHTTPClient httpClient = DefaultHTTPClient.create(httpClientConfig);

    final Client absmartlyClient = Client.create(clientConfig, httpClient);

    final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create()
        .setClient(absmartlyClient);

    final ABSmartly sdk = ABSmartly.create(sdkConfig);
    // ...
```

## Creating a New Context

### Synchronously

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("session_id", "5ebf06d8cb5d8137290c4abb64155584fbdb64d8");

final Context context = sdk.createContext(contextConfig)
    .waitUntilReady();
```

### Asynchronously

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("session_id", "5ebf06d8cb5d8137290c4abb64155584fbdb64d8");

final Context context = sdk.createContext(contextConfig)
    .waitUntilReadyAsync()
    .thenAccept(ctx -> System.out.printf("context ready!"));
```

### With Pre-fetched Data

Creating a context involves a round-trip to the A/B Smartly event collector.
We can avoid repeating the round-trip on the client-side by re-using data previously retrieved.

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("session_id", "5ebf06d8cb5d8137290c4abb64155584fbdb64d8");

final Context context = sdk.createContext(contextConfig)
    .waitUntilReady();

final ContextConfig anotherContextConfig = ContextConfig.create()
    .setUnit("session_id", "5ebf06d8cb5d8137290c4abb64155584fbdb64d8");

final Context anotherContext = sdk.createContextWith(anotherContextConfig, context.getData());
assert(anotherContext.isReady()); // no need to wait
```

The `ContextData` returned by `getData()` is shared with the context that installed it, so treat it as read-only. To change experiment definitions, call `refresh()`; do not edit that object in place.

### Refreshing the Context with Fresh Experiment Data

For long-running contexts, the context is usually created once when the application is first started.
However, any experiments being tracked in your production code, but started after the context was created, will not be triggered.
To mitigate this, we can use the `setRefreshInterval()` method on the context config.

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("session_id", "5ebf06d8cb5d8137290c4abb64155584fbdb64d8")
    .setRefreshInterval(TimeUnit.HOURS.toMillis(4)); // every 4 hours
```

Alternatively, the `refresh()` method can be called manually.
The `refresh()` method pulls updated experiment data from the A/B Smartly collector and will trigger recently started experiments when `getTreatment()` is called again.

```java
context.refresh();
```

### Setting Extra Units

You can add additional units to a context by calling the `setUnit()` or the `setUnits()` method.
This method may be used for example, when a user logs in to your application, and you want to use the new unit type to the context.
Please note that **you cannot override an already set unit type** as that would be a change of identity, and will throw an exception. In this case, you must create a new context instead.
The `setUnit()` and `setUnits()` methods can be called before the context is ready.

```java
context.setUnit("db_user_id", "1000013");

context.setUnits(Map.of(
    "db_user_id", "1000013"
));
```

## Basic Usage

### Selecting a Treatment

```java
if (context.getTreatment("exp_test_experiment") == 0) {
    // user is in control group (variant 0)
} else {
    // user is in treatment group
}
```

### Treatment Variables

```java
final Object variable = context.getVariable("my_variable");
```

### Peek at Treatment Variants

Although generally not recommended, it is sometimes necessary to peek at a treatment or variable without triggering an exposure.
The A/B Smartly SDK provides a `peekTreatment()` method for that.

```java
if (context.peekTreatment("exp_test_experiment") == 0) {
    // user is in control group (variant 0)
} else {
    // user is in treatment group
}
```

#### Peeking at Variables

```java
final Object variable = context.peekVariable("my_variable");
```

### Overriding Treatment Variants

During development, for example, it is useful to force a treatment for an experiment. This can be achieved with the `setOverride()` and/or `setOverrides()` methods.
The `setOverride()` and `setOverrides()` methods can be called before the context is ready.

```java
context.setOverride("exp_test_experiment", 1);
context.setOverrides(Map.of(
    "exp_test_experiment", 1,
    "exp_another_experiment", 0
));
```

## Advanced

### Context Attributes

The `setAttribute()` and `setAttributes()` methods can be called before the context is ready.

```java
context.setAttribute("user_agent", req.getHeader("User-Agent"));

context.setAttributes(Map.of(
    "customer_age", "new_customer"
));
```

### System Attributes

The configured `application` and `environment` names are always available as variables to audience filters and
assignment rule conditions, regardless of any flag. An attribute you set with the same name takes precedence, even
one set after the context is created (it re-checks cached assignments). Names that are unset or empty are left out.
These are not real attributes: they are not published (the collector adds `application` and `environment` to every
event server-side) and `getAttributes()`/`getAttribute()` do not return them. A context created without a client
(with the public `Context.create`, or through an `ABSmartly` with no client configured) has no `application` or
`environment` to expose.

`app_version` is no longer supplied to targeting. `ClientConfig.setApplicationVersion` only controls the
`X-Application-Version` request header; set an `app_version` attribute yourself if you want to target on it.

Set `includeSystemAttributes` to also add `sdk_name` and `sdk_version` to the attributes of every publish:

```java
final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("session_id", "5ebf06d8cb5d8137290c4abb64155584fbdb64d8")
    .setIncludeSystemAttributes(true);
```

They are stamped with the time of the earliest exposure or goal in the publish, and one you have set yourself with
the same name is sent only as your value. The option no longer publishes `application`, `environment` or
`app_version`. It is disabled by default.

### Assignment Rules

Experiments can define assignment rules on the Web Console. They are evaluated in order, and the first matching rule
decides the variant, taking precedence over holdout suppression, audience targeting, traffic allocation and custom
assignments. Holdouts are still evaluated and still record their own exposures.

- An `assign` rule gives a fixed variant.
- A `split` rule randomizes the unit over its own percentages, e.g. `20/30/50`. While the experiment's unit is missing,
  a split rule gives the full-on variant (0 for an experiment that is not full-on); once the unit is set, the
  variant is re-randomized, unless it was already exposed.

If the first matching rule's variant is out of range, or its split does not have one percentage per variant, it is
ignored and normal assignment applies; later rules are not tried.

A rule matches when its conditions evaluate to true against the context attributes and, if it is scoped to
environments, the client's environment is one of them. A rule without conditions always matches, and an empty
environments list means every environment. Environment names are case-sensitive. Contexts without a client have no
environment, so rules scoped to environments never match there. Rule-assigned exposures are flagged `ruleOverride` so
the backend can exclude them from analysis. `setOverride()` still takes precedence over every rule.

Conditions can compare versions with `semver_eq`, `semver_gt`, `semver_gte`, `semver_lt` and `semver_lte`, for
example against `app_version`. A leading `v` or `V` and build metadata are ignored, missing parts count as `0`, and a
pre-release is lower than its release (`1.0.0-beta < 1.0.0`).

### SDK Identification

The SDK sends `X-Agent: absmartly-java-sdk/<version>` when it publishes events, so the backend can report which SDK
versions your applications use.

### Tracking Goals

Goals are created in the A/B Smartly web console.

```java
context.track("payment", Map.of(
    "item_count", 1,
    "total_amount", 1999.99
));
```

### Publishing Pending Data

Sometimes it is necessary to ensure all events have been published to the A/B Smartly collector, before proceeding.
You can explicitly call the `publish()` or `publishAsync()` methods.

```java
context.publish();
```

The built-in publisher sends large queues as sequential requests. It targets 9 MiB of UTF-8 JSON per request and budgets
9,000 messages, counting each event once per unit. A single event can use the full 10 MiB body limit.
If the collector replies with HTTP 413, the SDK tries smaller batches. It keeps an event that cannot fit
on its own pending, reports a failed publish and lets other events through. Later publishes favour new and untried events.
If these also exceed a local or remote size limit, the next publish reserves a turn for a previously rejected event.
This can change delivery order.
Two consecutive single-event rejections for size or incomplete iterator data stop that publish attempt.
After the first remote 413 the SDK makes at most 32 more batch attempts per publish. If any events remain,
the publish fails. Several publishes may be needed to reach all deliverable events. Interrupted retries resume
with the remaining deferred events.

A custom `ContextEventHandler` receives the entire snapshot once per publish, as in previous versions.
It controls its own request limits and retries. If it forwards the snapshot to `DefaultContextEventHandler`,
the client accepts requests up to 10 MiB. The SDK keeps the whole snapshot pending if the handler fails.
The handler receives separate arrays and copies of unit and attribute records.
Replacing an array or one of its entries does not replace the retry queue. A forwarding handler
can change goal properties before retrying. The default writer reads the edited map and reuses the data
from unchanged iterators, including one-shot items inside maps returned by a repeatable iterable.

With the default serializer, the built-in publisher reuses each measured goal throughout a publish,
including local splits and retries after HTTP 413. If delivery fails, the next publish or close reads
repeatable nested values again. For example, you can clear an oversized list after a failed publish
and retry. The SDK keeps unchanged one-shot items in ordinary maps and sequences. Use repeatable
values for bean fields and polymorphic sequences. If an iterator itself exceeded the limit or failed
partway through encoding, every goal using that iterator in the same context fails, even on a later
publish or close. Other goals can still be delivered. Replace the failed iterator with a fresh one
before retrying. Do not share one-shot values across contexts.

The default writer caches the encoded sequence for each live iterator in the context. Deeply nested
iterators can each hold a copy of the same data, so memory use can exceed the request size. The SDK
uses weak references to the iterators and removes expired entries on subsequent publishes.

The built-in publisher captures complex attribute values once per publish when using the default serializer,
including an explicitly configured `new DefaultContextEventSerializer()`. Split publish notifications with this
serializer contain separate JSON copies of complex attributes and goal properties, so changing one
notification cannot change the next request. Immutable numbers in top-level goal properties keep their Java types.
Mutable numbers such as `AtomicInteger` are captured by value.
The copies preserve the numeric values sent, including large integers and precise decimals. Java types can
differ from the original values. Jackson still controls the encoding of annotated bean fields.
Use repeatable attribute values when supplying a custom handler.
Custom serializers and supplied Jackson writers still control how they encode the original values.

With the built-in publisher, concurrent calls share one follow-up request sequence for new events.
If the initial context load fails, a publish already in progress and its previously requested follow-up can
finish. A publish-error callback can request a retry of earlier events. Events tracked after the load failure
still count as pending until a flush, but never reach the collector.
If a timer fires during a publish that fails, new events get one more automatic attempt after the publish delay.
The default HTTP client uses a 30-second response timeout for PUT requests.
Close waits for an active publish. If it fails, close also fails and leaves the
context open for another attempt. While the context is open, calling `close()` or `publish()` from the publish or publish-error
logger starts the operation without waiting on the callback itself. Use the async forms to observe completion.

A failed publish reports one error to the logger, including when a timer started it.
Limit retries requested by an error callback. Each failed retry can invoke the callback again.
Inside a publish or publish-error callback, do not block on a publish or close future. It may need
that callback to return before it can complete.

Each accepted request emits its own publish event. If a later request fails, only rejected and unsent events
return to the queue ahead of newly tracked events. Retry by publishing again. A timeout after the collector
accepted a request can still cause duplicates. The queue lives in memory and can grow during a prolonged outage.

A custom `ContextEventHandler` controls its own serialisation and network limits. The built-in client checks
the final byte count even when you supply a custom serialiser.

### Finalizing

The `close()` and `closeAsync()` methods will ensure all events have been published to the A/B Smartly collector, like `publish()`, and will also "seal" the context, throwing an error if any method that could generate an event is called.

```java
context.close();
```

### Switchback Experiments

Switchback experiments need no new API: `getTreatment`, `peekTreatment` and the variable methods return the variant for the current time period, and the SDK emits one exposure per period while time moves forward. A switchback is clustered by attribute: the experiment links one or more unit types to an attribute path, so set those units and attributes on the context. The first linked unit whose attribute holds a value serves the experiment, and that value is its cluster. Units of the experiment's linked types that disagree on the value, carry a value outside the experiment's allowed values, or carry no value at all get the control variant and record no exposure. Holdouts do not apply to switchbacks. Assignment rules do apply, ahead of the time schedule.

```java
context.setUnit("store_id", "store-0042");
context.setAttribute("store", Collections.singletonMap("region", "lisbon"));
int treatment = context.getTreatment("exp_switchback_pricing");
```

The order of an experiment's `switchbackClusters` map is part of its meaning (the first linked unit with a value serves), so `Experiment.equals` and `hashCode` are order-sensitive on that field: experiments whose maps hold the same entries in a different order are not equal.

See [SWITCHBACK.md](SWITCHBACK.md) for the serving rules, the exposure deduplication bound, the minimum SDK version and how older SDKs behave.

### Custom Event Logger

The A/B Smartly SDK can be instantiated with an event logger used for all contexts.
In addition, an event logger can be specified when creating a particular context, in the `ContextConfig`.

```java
public class CustomEventLogger implements ContextEventLogger {
    @Override
    public void handleEvent(Context context, ContextEventLogger.EventType event, Object data) {
        switch (event) {
        case Exposure:
            final Exposure exposure = (Exposure)data;
            System.out.printf("exposed to experiment %s", exposure.name);
            break;
        case Goal:
            final GoalAchievement goal = (GoalAchievement)data;
            System.out.printf("goal tracked: %s", goal.name);
            break;
        case Error:
            System.out.printf("error: %s", data);
            break;
        case Publish:
        case Ready:
        case Refresh:
        case Close:
            break;
        }
    }
}
```

Usage:

```java
// For all contexts, during SDK initialization
final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create();
sdkConfig.setContextEventLogger(new CustomEventLogger());

// OR, alternatively, during a particular context initialization
final ContextConfig contextConfig = ContextConfig.create();
contextConfig.setEventLogger(new CustomEventLogger());
```

**Event Types**

| Event      | When                                                       | Data                                   |
| ---------- | ---------------------------------------------------------- | -------------------------------------- |
| `Error`    | `Context` receives an error                                | `Throwable` object                     |
| `Ready`    | `Context` turns ready                                      | `ContextData` used to initialize       |
| `Refresh`  | `Context.refresh()` method succeeds                        | `ContextData` used to refresh          |
| `Publish`  | An individual publish request succeeds                        | `PublishEvent` sent to collector       |
| `Exposure` | `Context.getTreatment()` succeeds on first exposure        | `Exposure` enqueued for publishing     |
| `Goal`     | `Context.track()` method succeeds                          | `GoalAchievement` enqueued for publishing |
| `Close`    | `Context.close()` method succeeds the first time           | `null`                                 |

## Platform-Specific Examples

### Using with Spring Boot

```java
// Application.java
import com.absmartly.sdk.*;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;

@SpringBootApplication
public class Application {

    @Value("${absmartly.endpoint}")
    private String endpoint;

    @Value("${absmartly.apiKey}")
    private String apiKey;

    @Value("${absmartly.application}")
    private String application;

    @Value("${absmartly.environment}")
    private String environment;

    @Bean
    public ABSmartly absmartly() {
        final ClientConfig clientConfig = ClientConfig.create()
            .setEndpoint(endpoint)
            .setAPIKey(apiKey)
            .setApplication(application)
            .setEnvironment(environment);

        final Client client = Client.create(clientConfig);

        final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create()
            .setClient(client);

        return ABSmartly.create(sdkConfig);
    }

    public static void main(String[] args) {
        SpringApplication.run(Application.class, args);
    }
}

// application.properties
absmartly.endpoint=https://your-company.absmartly.io/v1
absmartly.apiKey=YOUR-API-KEY
absmartly.application=website
absmartly.environment=production

// ProductController.java
import com.absmartly.sdk.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.servlet.ModelAndView;
import jakarta.servlet.http.HttpSession;

@Controller
public class ProductController {

    @Autowired
    private ABSmartly absmartly;

    @GetMapping("/product")
    public ModelAndView showProduct(HttpSession session) {
        final ContextConfig contextConfig = ContextConfig.create()
            .setUnit("session_id", session.getId());

        final ModelAndView mav = new ModelAndView();

        try (Context context = absmartly.createContext(contextConfig)
                .waitUntilReady()) {
            final int treatment = context.getTreatment("exp_product_layout");

            if (treatment == 0) {
                mav.setViewName("product_control");
            } else {
                mav.setViewName("product_treatment");
            }
        }

        return mav;
    }
}
```

### Using with Jakarta EE / JAX-RS

```java
// ABSmartlyProducer.java
import com.absmartly.sdk.*;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Produces;

@ApplicationScoped
public class ABSmartlyProducer {

    @Produces
    @ApplicationScoped
    public ABSmartly produceABSmartly() {
        final ClientConfig clientConfig = ClientConfig.create()
            .setEndpoint(System.getenv("ABSMARTLY_ENDPOINT"))
            .setAPIKey(System.getenv("ABSMARTLY_API_KEY"))
            .setApplication("website")
            .setEnvironment(System.getenv("ENV"));

        final Client client = Client.create(clientConfig);

        final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create()
            .setClient(client);

        return ABSmartly.create(sdkConfig);
    }
}

// ProductResource.java
import com.absmartly.sdk.*;
import jakarta.inject.Inject;
import jakarta.ws.rs.GET;
import jakarta.ws.rs.Path;
import jakarta.ws.rs.core.Response;
import jakarta.servlet.http.HttpServletRequest;

@Path("/product")
public class ProductResource {

    @Inject
    private ABSmartly absmartly;

    @Inject
    private HttpServletRequest request;

    @GET
    public Response getProduct() {
        final String sessionId = request.getSession().getId();

        final ContextConfig contextConfig = ContextConfig.create()
            .setUnit("session_id", sessionId);

        try (Context context = absmartly.createContext(contextConfig)
                .waitUntilReady()) {
            final int treatment = context.getTreatment("exp_product_layout");

            return Response.ok()
                .entity(Map.of("treatment", treatment))
                .build();
        }
    }
}
```

### Using with Android Activities

```java
// MainActivity.java
import android.os.Bundle;
import androidx.appcompat.app.AppCompatActivity;
import com.absmartly.sdk.*;
import java.util.UUID;

public class MainActivity extends AppCompatActivity {

    private static ABSmartly sdk;
    private Context absmartlyContext;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        // Initialize SDK once (typically in Application class)
        if (sdk == null) {
            final ClientConfig clientConfig = ClientConfig.create()
                .setEndpoint("https://your-company.absmartly.io/v1")
                .setAPIKey("YOUR-API-KEY")
                .setApplication("android-app")
                .setEnvironment("production");

            final Client client = Client.create(clientConfig);

            final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create()
                .setClient(client);

            sdk = ABSmartly.create(sdkConfig);
        }

        // Create context for this user
        String deviceId = getDeviceId(); // Get from SharedPreferences

        final ContextConfig contextConfig = ContextConfig.create()
            .setUnit("device_id", deviceId);

        final Context contextInstance = sdk.createContext(contextConfig);
        absmartlyContext = contextInstance;

        contextInstance.waitUntilReadyAsync()
            .thenAccept(ctx -> {
                runOnUiThread(() -> setupUI(ctx));
            })
            .exceptionally(throwable -> {
                runOnUiThread(() -> setupUIWithDefault());
                return null;
            });
    }

    private void setupUI(Context context) {
        int treatment = context.getTreatment("exp_button_color");

        if (treatment == 0) {
            setContentView(R.layout.activity_main_control);
        } else {
            setContentView(R.layout.activity_main_treatment);
        }
    }

    private void setupUIWithDefault() {
        setContentView(R.layout.activity_main_control);
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        if (absmartlyContext != null) {
            absmartlyContext.close();
        }
    }

    private String getDeviceId() {
        // IMPORTANT: Device ID must be persisted across app sessions in SharedPreferences
        // to ensure consistent experiment assignments for the same user/device.
        // This example uses a random UUID for demonstration purposes only.
        return UUID.randomUUID().toString();
    }
}
```

## Advanced Request Configuration

### HTTP Request Timeout Override

Configure timeout for individual requests using DefaultHTTPClientConfig:

```java
import com.absmartly.sdk.*;

// Create HTTP client with custom timeout
final DefaultHTTPClientConfig httpClientConfig = DefaultHTTPClientConfig.create()
    .setConnectTimeout(1500)    // 1.5 seconds
    .setConnectionRequestTimeout(1500);

final DefaultHTTPClient httpClient = DefaultHTTPClient.create(httpClientConfig);

final ClientConfig clientConfig = ClientConfig.create()
    .setEndpoint("https://your-company.absmartly.io/v1")
    .setAPIKey("YOUR-API-KEY")
    .setApplication("website")
    .setEnvironment("development");

final Client client = Client.create(clientConfig, httpClient);

final ABSmartlyConfig sdkConfig = ABSmartlyConfig.create()
    .setClient(client);

final ABSmartly sdk = ABSmartly.create(sdkConfig);

final ContextConfig contextConfig = ContextConfig.create()
    .setUnit("session_id", "abc123");

final Context context = sdk.createContext(contextConfig)
    .waitUntilReady();
```

### Request Cancellation with CompletableFuture

Cancel inflight requests when user navigates away:

```java
import com.absmartly.sdk.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.*;

public class CancellableContextExample {

    public static void main(String[] args) throws Exception {
        final ABSmartly sdk = ABSmartly.builder()
            .endpoint("https://your-company.absmartly.io/v1")
            .apiKey("YOUR-API-KEY")
            .application("website")
            .environment("development")
            .build();

        final ContextConfig contextConfig = ContextConfig.create()
            .setUnit("session_id", "abc123");

        final Context context = sdk.createContext(contextConfig);

        // Create future for context initialization
        final CompletableFuture<Context> future = context.waitUntilReadyAsync();

        // Cancel after 1.5 seconds if not ready
        final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(1);
        scheduler.schedule(() -> {
            if (!future.isDone()) {
                future.cancel(true);
                System.out.println("Context creation cancelled");
            }
        }, 1500, TimeUnit.MILLISECONDS);

        try {
            final Context readyContext = future.get();
            System.out.println("Context ready!");
            readyContext.close();
        } catch (CancellationException e) {
            System.out.println("Context creation was cancelled");
        } catch (ExecutionException e) {
            System.out.println("Context creation failed: " + e.getCause());
        } finally {
            scheduler.shutdown();
        }
    }
}
```

### Android Activity Lifecycle Cancellation

```java
import android.os.Bundle;
import androidx.appcompat.app.AppCompatActivity;
import com.absmartly.sdk.*;
import java.util.concurrent.CompletableFuture;

public class MainActivity extends AppCompatActivity {

    private static ABSmartly sdk; // Initialize SDK once (typically in Application class)
    private CompletableFuture<Context> contextFuture;
    private Context absmartlyContext;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        final ContextConfig contextConfig = ContextConfig.create()
            .setUnit("device_id", getDeviceId());

        absmartlyContext = sdk.createContext(contextConfig);
        contextFuture = absmartlyContext.waitUntilReadyAsync();

        contextFuture.thenAccept(ctx -> {
            runOnUiThread(() -> setupUI(ctx));
        });
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();

        // Cancel ongoing context creation if activity is destroyed
        if (contextFuture != null && !contextFuture.isDone()) {
            contextFuture.cancel(true);
        }

        if (absmartlyContext != null) {
            absmartlyContext.close();
        }
    }
}
```

## About A/B Smartly

**A/B Smartly** is the leading provider of state-of-the-art, on-premises, full-stack experimentation platforms for engineering and product teams that want to confidently deploy features as fast as they can develop them.
A/B Smartly's real-time analytics helps engineering and product teams ensure that new features will improve the customer experience without breaking or degrading performance and/or business metrics.

### Have a look at our growing list of clients and SDKs:
- [Java SDK](https://www.github.com/absmartly/java-sdk) (this package)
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
