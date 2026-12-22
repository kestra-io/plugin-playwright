<p align="center">
  <a href="https://www.kestra.io">
    <img src="https://kestra.io/banner.png" alt="Kestra workflow orchestrator" />
  </a>
</p>

# Kestra Playwright plugin

Run declarative browser checks from Kestra flows. The `Check` task connects to a remote Playwright server, opens one browser context, performs an ordered list of interactions and assertions, and closes the session when it finishes.

The task supports Chromium, Firefox, and WebKit with these actions:

- `NAVIGATE`, `CLICK`, `FILL`, `PRESS`, and `WAIT_FOR`
- `ASSERT_VISIBLE`, `ASSERT_TEXT`, `ASSERT_URL`, and `ASSERT_TITLE`
- `SCREENSHOT`

Named screenshots are stored in Kestra internal storage. By default a failed action stores a full-page screenshot and a trace. For runs containing `FILL` or `PRESS`, the failure screenshot is still stored, but the trace is skipped unless you set `trace: ALWAYS`. Screenshots and traces may show entered values, so limit access to stored artifacts. Assertion failures for runs with `FILL` or `PRESS` hide the actual page text and title unless `includeActualValue: true`. Failure messages identify the action and artifact locations while omitting sensitive parts of URLs.

Use `actionTimeout` to limit each browser action (default `PT30S`); Kestra's standard `timeout` limits the whole task.

## Start a Playwright server

The server and Java client must use the same Playwright version. This plugin currently uses Playwright `1.63.0`:

```bash
docker run --rm -p 3000:3000 mcr.microsoft.com/playwright:v1.63.0-noble \
  npx -y playwright@1.63.0 run-server --port 3000 --host 0.0.0.0
```

The WebSocket endpoint is `ws://localhost:3000/`; use `wss://` when the server is behind TLS. Store it as a Kestra secret for shared environments.

Allow only trusted Playwright endpoints through the worker's network egress policy. The plugin validates the WebSocket scheme and does not restrict the destination host.

The worker starts a local Playwright Node driver for each run, which adds startup time; browsers run on the remote server. Browser downloads are disabled on the worker.

Node.js, which runs the Playwright driver, is not part of the plugin. The first run on a Linux x64 or ARM64 worker downloads Node.js `v24.21.0` (about 60 MB) over HTTPS from `nodejs.org`, checks its SHA-256, and caches it under `kestra-playwright-<user>/`, where `<user>` is the OS user of the worker. The cache is in the directory set by the `playwright.driver.tmpdir` system property, or in the Java temp directory otherwise; that directory must allow executing files. Runs on the same worker share one download, which continues when a run times out or is killed, so a retry can use it. Without a persistent temp directory, every new worker instance downloads Node.js again.

The download uses the JVM proxy properties (`https.proxyHost`, `https.proxyPort`). It does not read `HTTPS_PROXY` and does not support proxies that require authentication.

For offline workers, such proxies, or to skip the download, set the `PLAYWRIGHT_NODEJS_PATH` environment variable on the worker to a local Node.js `v24.21.0` binary. Nothing is downloaded either when the Playwright settings already provide Node.js: the `playwright.nodejs.path` system property, or a preinstalled driver set with the `playwright.cli.dir` system property or the `PLAYWRIGHT_DRIVER_DIR` environment variable.

## Example

```yaml
id: check_public_page
namespace: company.team

tasks:
  - id: check
    type: io.kestra.plugin.playwright.Check
    serverUrl: "{{ secret('PLAYWRIGHT_SERVER_URL') }}"
    actions:
      - action: NAVIGATE
        url: https://example.com
      - action: ASSERT_TITLE
        title: Example Domain
      - action: ASSERT_VISIBLE
        selector: h1
      - action: SCREENSHOT
        name: example.png
        fullPage: true
```

## Proxy

Set the optional `proxy` property (`type`, `address`, `port`, `username`, `password`) to send browser traffic through an HTTP or SOCKS proxy. `type` defaults to `DIRECT` (no proxy), so set it to `HTTP` or `SOCKS` to enable the proxy; `address`, `port` or credentials with `DIRECT` are rejected. The proxy is applied by the remote Playwright server, so it must be reachable from that server. The WebSocket connection from the worker to `serverUrl` is not proxied, and the worker's system proxy settings are not used. Credentials are supported for HTTP proxies only; keep them in Kestra secrets. Playwright records proxy credentials in traces, so with credentials the `ON_FAILURE` trace is skipped (like for `FILL` or `PRESS`), and `trace: ALWAYS` stores a trace that exposes them.

```yaml
proxy:
  type: HTTP
  address: proxy.example.com
  port: 3128
  username: "{{ secret('PROXY_USERNAME') }}"
  password: "{{ secret('PROXY_PASSWORD') }}"
```

## Build and test

The integration tests build a pinned Playwright server image with Testcontainers, so Docker and npm registry access are needed for the initial image build. The server uses the installed package at container startup without downloading it again.

```bash
./gradlew test
./gradlew build
```

To load the plugin in a local Kestra instance:

```bash
./gradlew shadowJar
docker compose up
```

The Kestra UI is then available at [localhost:8080](http://localhost:8080).

## Documentation

- [Plugin documentation](src/main/resources/doc/io.kestra.plugin.playwright.md)
- [Kestra plugin developer guide](https://kestra.io/docs/plugin-developer-guide/)

## License

Apache 2.0 © Kestra Technologies
