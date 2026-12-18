# Contributing to the A/B Smartly Java SDK

The A/B Smartly Java SDK is an open source project and we welcome your feedback and contributions.
The information below describes how to build and test the project, and how to submit a pull request.

## Development

### Development process

1. Fork the repository and create a topic branch from `main` branch. Please use a descriptive name for your branch.
2. While developing, use descriptive messages in your commits. Avoid short or meaningless sentences like: "fix bug".
3. Make sure to add tests for both positive and negative cases.
4. Run the linter script of the project and fix any issues you find.
5. Run the build script and make sure it runs with no errors.
6. Run all tests and make sure there are no failures.
7. `git push` your changes to GitHub within your topic branch.
8. Open a Pull Request from your forked repo and into the `main` branch of the original repository.
9. When creating your PR, please fill out all the fields of the PR template, as applicable, for the project.
10. Check for conflicts once the pull request is created to make sure your PR can be merged cleanly into `main`.
11. Keep an eye out for any feedback or comments from A/B Smartly's SDK team.

### Building the SDK

The SDK sources live in `core-api` and target Java 11. `core-api/src/main` is the core that Android also loads (through kotlin-sdk and android-sdk), so it must not use `java.net.http` and is checked against the Android API level 24 signature (Animal Sniffer). The default `java.net.http` transport lives in `core-api/src/jdk` and is only loaded by name when no transport is supplied. Jackson is shaded into the jar under `com.absmartly.sdk.internal.shaded.jackson`; the build fails if an unrelocated Jackson class ends up in it.

Every public package is `@NullMarked` (JSpecify): annotate nullable parameters and results with `@Nullable`.

```
./gradlew build
```

### Running tests

The project includes unit tests.

All tests can be run at once with the following command:

```
./gradlew test
```

`./gradlew check` and `./gradlew build` also run the tests on a JDK 25 runtime (`testJdk25`). Gradle downloads JDK 25 on the first run if it is not installed. To skip it, for example when offline, pass `-PskipJdk25`:

```
./gradlew build -PskipJdk25
```

`:core-api:testRecordsJdk17` and `:core-api:testRecordsJdk21` run the records tests (`core-api/src/records`, compiled
at release 17) on those JDKs with an application's classpath: the shaded jar, its published dependencies and JUnit
only. CI's `records` job runs both. They are not part of `check`.

`r8-check` minifies a probe app with R8 against the jar's own consumer rules twice: against the JDK, then runs the
minified probe; and against an Android-like library (only `java.base` and `java.logging`), where it is only minified, to
check that the shipped rules leave no unresolved reference. It downloads R8 from Google's Maven repository; pass `-PskipR8Check` to skip it offline.

### Formatting and static analysis checks

You can run all formatting and static analysis checks at once with the following command:
```
./gradlew check
```

# Contact

If you have any other questions or need to contact us directly we can be reached at sdk@absmartly.com
