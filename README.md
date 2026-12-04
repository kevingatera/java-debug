# Java Debug Server: CoderSports fork

This fork adds one module, `com.microsoft.java.debug.standalone`, so the
debugger core runs on its own over stdio, without the Eclipse JDT language
server. CoderSports uses it for "Step through": a learner's program is paused
on the first line of `main` and walked line by line inside the learner's own
container, where every megabyte counts.

What changed, and why:

- **New module, no core changes.** `com.microsoft.java.debug.standalone`
  registers the few providers the core needs (the JDI connector, source files
  found under the session's `sourcePaths`) and declines the ones that need a
  Java compiler: breakpoints by source line, expression evaluation,
  completions and hot code replace. Attach, method breakpoints
  (`Class#method`), stepping with step filters, stack, scopes, variables,
  pause and disconnect work as upstream.
- **It exits after `disconnect`**, so ending a session leaves no process.
- **One jar.** `mvn -pl com.microsoft.java.debug.standalone -am package` builds
  `target/java-debug-standalone.jar` (about 4 MB), run with
  `java -XX:+UseSerialGC -Xmx64m -XX:TieredStopAtLevel=1 -jar java-debug-standalone.jar`.

Why not the usual setup: inside the language server the debugger added about
240 MiB to a paused 18 MiB program (about 150 MiB with a tuned JVM) and took
2.5 s to pause; standalone it adds about 38 MiB and pauses in 0.33 s. The
measurements and the walk that proves stepping are in
[`com.microsoft.java.debug.standalone/proof`](com.microsoft.java.debug.standalone/proof).

The licence is unchanged: Eclipse Public License 1.0 ([LICENSE.txt](LICENSE.txt)).

---

# Java Debug Server for Visual Studio Code

## Overview

The Java Debug Server is an implementation of Visual Studio Code (VSCode) Debug Protocol. It can be used in Visual Studio Code to debug Java programs.

## Features
- Launch/Attach
- Breakpoints
- Exceptions
- Pause & Continue
- Step In/Out/Over
- Variables
- Callstacks
- Threads
- Debug console

## Background

The Java Debug Server is the bridge between VSCode and JVM. The implementation is based on JDI ([Java Debug Interface](https://docs.oracle.com/javase/7/docs/jdk/api/jpda/jdi/)). It works with [Eclipse JDT Language Server](https://github.com/vscjavaci/eclipse.jdt.ls) as an add-on to provide debug functionalities.

## Repository Structure

- com.microsoft.java.debug.core - the core logic of the debug server
- com.microsoft.java.debug.plugin - wraps the debug server into an Eclipse plugin to work with Eclipse JDT Language Server

## Installation

### Windows:
```
mvnw.cmd clean install
```
### Linux and macOS:
```
./mvnw clean install
```


## Usage with eclipse.jdt.ls

To use `java-debug` as a [jdt.ls](https://github.com/eclipse/eclipse.jdt.ls) plugin, an [LSP client](https://langserver.org/) has to launch [jdt.ls](https://github.com/eclipse/eclipse.jdt.ls) with `initializationOptions` that contain the path to the built `java-debug` jar within a `bundles` array:


```
{
    "initializationOptions": {
        "bundles": [
            "path/to/microsoft/java-debug/com.microsoft.java.debug.plugin/target/com.microsoft.java.debug.plugin-<version>.jar"
        ]
    }
}
```

Editor extensions like [vscode-java](https://github.com/redhat-developer/vscode-java) take care of this.


Once `eclipse.jdt.ls` launched, the client can send a [Command](https://microsoft.github.io/language-server-protocol/specifications/specification-current/#command) to the server to start a debug session:

```
{
  "command": "vscode.java.startDebugSession"
}
```

The response to this request will contain a port number on which the debug adapter is listening, and to which a client implementing the debug-adapter protocol can connect to.


License
-------
EPL 1.0, See [LICENSE](LICENSE.txt) file.
