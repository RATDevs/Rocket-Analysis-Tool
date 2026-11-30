# Rocket Analysis Tool (RAT)

**Version 0.9.2 - Beta**

RAT is free and open-source software published under the [Apache License 2.0](LICENSE.txt).

- [Latest releases](https://github.com/RATDevs/Rocket-Analysis-Tool/releases)
- [Source repository](https://github.com/RATDevs/Rocket-Analysis-Tool/)

## Requirements

- JDK 21 (LTS)
- Internet access when using OpenStreetMap

## Developer setup

Set `JAVA_HOME` to a JDK 21 installation before compiling or running RAT.

Linux/macOS:

```sh
export JAVA_HOME=/path/to/jdk-21
```

Windows PowerShell:

```powershell
$env:JAVA_HOME="C:\Program Files\Java\jdk-21"
```

## Build and run

Build from the repository root with Maven:

```sh
mvn clean verify
```

Run the calculation smoke test after building:

```sh
java -cp target/rocket-analysis-tool.jar rat.main.CalculationTest
```

Launch the application from the repository root:

```sh
java -jar target/rocket-analysis-tool.jar
```

The executable JAR includes the language bundles and bundled runtime libraries. Run it with the repository root as the working directory so that mutable files continue to use `config/`, `Rockets/`, and `LastRun/`.

The [session and shared service contract review](docs/session-service-contract.txt)
records the MCP and CLI boundary, lifecycle, and compatibility decisions.
The embedded service owns process-local sessions; clients must keep its process
alive for multi-call workflows. The GUI continues to use its existing project
and tab workflow.

## MCP Integration (Embedded)

Build RAT with `mvn clean verify`, then configure an MCP-capable client to start
the embedded stdio server from the repository root. For VS Code, save this as
`.vscode/mcp.json` (adjust the JAR path if the project is elsewhere):

```json
{
  "servers": {
    "rocket-analysis-tool": {
      "type": "stdio",
      "command": "java",
      "args": [
        "-cp",
        "${workspaceFolder}/target/rocket-analysis-tool.jar",
        "rat.service.mcp.EmbeddedMcpStdioAdapter"
      ],
      "cwd": "${workspaceFolder}"
    }
  }
}
```

The adapter implements MCP `initialize`, `tools/list`, and `tools/call` over
newline-delimited JSON-RPC on stdin/stdout. It exposes session creation,
trusted local project loading, parameter updates, asynchronous simulation
run/stop, result paging, and JSON/CSV export. Keep the server process alive
between calls: session IDs are UUIDs owned only by that process. Calculation
diagnostics go to stderr; stdout is reserved for MCP JSON-RPC messages.
`session_load` accepts only trusted local legacy project files and applies a
restrictive Java deserialization filter. Do not load files from untrusted
sources.

For a step-by-step workflow, tool reference, and troubleshooting, see the
[MCP adapter user guide](docs/mcp-adapter-guide.txt).

## CLI + MCP Usage Model

MCP is the primary interface for AI agents; the CLI is the companion for CI/CD,
scripted batch runs and local debugging without an MCP client. Both are thin
adapters over the same `rat.service.SessionService`, so validation rules, session
states and error categories (`validation_error`, `domain_error`, `internal_error`)
are identical. CLI JSON output uses the same `{"contractVersion":1,"ok":...}`
envelope as the MCP tools and prints only that envelope to stdout (diagnostics go
to stderr).

Unlike the MCP server, CLI sessions survive between invocations: each session is
stored in a workspace directory (`--workspace`, `$RAT_CLI_WORKSPACE`, default
`./.rat-cli`) with per-session file locking. The CLI is available from the built
JAR as `java -jar target/rocket-analysis-tool.jar <command>` (any arguments select
CLI mode; no arguments start the GUI) or `java -cp target/rocket-analysis-tool.jar rat.cli.RatCli`.

```text
rat session create
rat session list
rat session show   --session-id <id>
rat session update --session-id <id> [--calculator forward_euler] [--time-step-seconds 0.01]
                   [--cancel-time-seconds 5] [--output-interval 0:1 ...] [--rocket-xml-path <file>]
                   [--parameters '<json>'] (all MCP parameter names have a flag)
rat simulation run  --session-id <id>
rat simulation stop --session-id <id>
rat results get     --session-id <id> [--offset 0] [--limit 1000]
rat results export  --session-id <id> --format json|csv --out <path> [--overwrite]
```

Global flags (accepted before or after the subcommand): `--help`, `--version`,
`--verbose`, `--output json|text` (default `text`), `--workspace <dir>`.

`simulation run` blocks until the simulation ends and returns the completed
session, so a script can use its exit code directly. If the run failed or was
cancelled it returns `domain_error` (`simulation_failed` / `simulation_cancelled`).
`simulation stop` is issued from another process and makes the running process
cancel. A run whose process disappeared is reported as `failed` on next access.

Exit codes: `0` success, `1` internal_error, `2` validation_error (including bad
command-line usage), `3` domain_error (for example `session_not_found`,
`invalid_state`, `destination_exists`, `simulation_failed`).

CI scripting example:

```sh
set -e
RAT="java -jar target/rocket-analysis-tool.jar --output json"
ID=$($RAT session create | jq -r .data.sessionId)
$RAT session update --session-id "$ID" --rocket-xml-path Rockets/test_rocket1.xml \
     --calculator forward_euler --time-step-seconds 0.01 --cancel-time-seconds 5 > /dev/null
$RAT simulation run --session-id "$ID" > /dev/null   # non-zero exit on failure
$RAT results export --session-id "$ID" --format csv --out results.csv --overwrite
```

## Bundled libraries

- `Libs/jmathplotOWN.jar`
- JXMapViewer2 2.8.1 and its Maven dependencies
- FlatLaf 3.8 (Apache License 2.0)

Third-party license notices are in [`docs/licenses/third-party/`](docs/licenses/third-party/).
SwingX was removed because the map now uses JXMapViewer2 and no remaining code
depends on SwingX.
JXMapViewer2 is licensed under the LGPL-3.0; its source is available at
https://github.com/msteiger/jxmapviewer2. RAT's source and Maven build allow
rebuilding the application with a modified version of the library.

RAT uses FlatLaf's light theme. A light/dark setting is not offered for now:
some input fields and graph/map visuals use fixed colors that need a separate
dark-theme compatibility review before a dark theme can be supported.

### JMathPlot

The plotting JAR is derived from [JMathPlot](https://github.com/yannrichet/jmathplot)
by Yann Richet. The repository's existing [BSD 3-clause notice](docs/licenses/third-party/jmathplot/LICENSE.txt)
attributes it to Yann Richet, copyright 2003. The binary contains no license,
source, or version metadata. It was already present in RAT's
[initial 2013 commit](https://github.com/RATDevs/Rocket-Analysis-Tool/commit/ba3da45c9ec16532b6c2c6b4772c4c3bf7356bf9);
its exact upstream revision, build process, and any RAT-specific source changes
are not known. The `1.0` in the Maven system dependency is a local placeholder,
not evidence of an upstream version.

Comparison with the Maven Central artifact
[`com.github.yannrichet:JMathPlot:1.0.1`](https://central.sonatype.com/artifact/com.github.yannrichet/JMathPlot/1.0.1)
([upstream tag](https://github.com/yannrichet/jmathplot/tree/1.0.1)):

- SHA-256: bundled JAR `f454855b793195c7591b5f73961f4ff966d0925c9f9db5268a18711bfbac9a5b`;
  upstream artifact `1e6a2e36554f6c03d48406fb5a1a5fe5d6016ad27b3a77e057ddd6f1eb6fd000`.
- Comparing ZIP class entries gives 113 bundled and 110 upstream classes:
  93 names are shared, all with differing bytes; 20 are bundled-only and 17
  upstream-only. The bundled JAR includes `org.math.io` classes, whereas
  the upstream Maven release depends on separate JMathIO and JMathArray
  artifacts. It has `SetScalesFrame`; upstream has `ScalesFrame`, `DataFrame`,
  and extra plotting utilities.
- `javap` shows the same public `Plot2DPanel` signatures, but upstream adds
  bounds-adjustment APIs to `PlotPanel`/`PlotCanvas` and changes the canvas
  data and scales frame APIs. The bundled `PlotPanel` targets Java 7 class
  files; upstream targets Java 6. Compiler differences alone can change
  class bytes, so this comparison does **not** establish which differences
  are local modifications or enumerate their behavioral effects.

To reproduce the comparison, obtain the upstream artifact with
`mvn dependency:get -Dartifact=com.github.yannrichet:JMathPlot:1.0.1`,
compare the JARs with `sha256sum` and `jar tf`, and inspect class APIs with
`javap -classpath <jar> org.math.plot.PlotPanel` (and similarly for
`Plot2DPanel` and `org.math.plot.canvas.PlotCanvas`).

**Decision:** retain the bundled JAR unchanged for now. Replacing it with
the inactive upstream release would not resolve the unknown patch history,
and switching to a maintained library such as JFreeChart would require
revalidating interactions, legends, colors, scaling, and export controls.
Both graph tabs therefore continue using the same binary and behavior:
the main graph supports multiple plots and interactive controls, while the
summary graphs suppress canvas interaction and open a graph on click.
The system-scoped dependency and unmaintained, unreproducible binary remain
risks. Before replacing it, recover the original source/patches if possible
and compare these graph workflows and packaged output against the replacement.

## OpenStreetMap tiles

The map uses the public OpenStreetMap tile service under its
[tile usage policy](https://operations.osmfoundation.org/policies/tiles/).
Tiles are cached in `~/.rocket-analysis-tool/tilecache` and retained until
that directory is deleted. Delete it if updated map tiles are needed. The
service is intended for light use; heavy use requires another tile provider.

## Archived reference material

[`docs/archive/matlab-reference/`](docs/archive/matlab-reference/) contains legacy MATLAB scripts. They are not part of the active Java application or its build.
