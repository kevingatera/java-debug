# Proof: paused cost and a stepped walk

Measured on 2026-12-04 in `eclipse-temurin:17-jdk-jammy` (the CoderSports Java
runtime's base), with a 2 GiB container limit.

The learner's program, [`Main.java`](Main.java), is a loop in a helper method
and one `Scanner` question. It is compiled with `javac -g` and started the
way Step through starts it, listening on loopback inside the container:

    java -agentlib:jdwp=transport=dt_socket,server=y,suspend=y,quiet=y,address=127.0.0.1:5005 -cp .codersports-build Main

[`driver.py`](driver.py) is a stdio DAP client: it attaches, sets a method
breakpoint on `Main#main`, and steps as a learner would. Memory is the
container's cgroup usage minus inactive file, sampled every 0.5 s for 20 s
while paused ([`mem.sh`](mem.sh)). Each option ran in a fresh container, after
the same program idling under a plain Run in that container (18.4 MiB).

| Option | Paused total, median / peak | Extra over Run | First pause, median of 5 | Image gains |
| --- | --- | --- | --- | --- |
| java-debug in jdtls 1.63, usual flags | 258.3 / 259.1 MiB | about 240 MiB | 2.71 s | jdtls 53 MB + a Java 25 JDK (jdtls needs 25) |
| java-debug in jdtls, Serial GC, `-Xmx256m` | 166.8 / 167.7 MiB | about 148 MiB | 2.41 s | the same |
| this module, standalone | 55.9 / 56.0 MiB | about 38 MiB | 0.35 s | one 4.3 MB jar; runs on the image's own JDK 17 |

The jdtls runs had no project to import; a real project costs more.
The standalone adapter's peak across a whole walk was 56.3 MiB total.

## The walk

Run with `FUNCTION_BREAKPOINT=1 driver.py <container> b walk`:

| Step | Lands on |
| --- | --- |
| start | `main`, line 13 |
| Next line | 14 |
| Go into on `System.out.print` | 15 (JDK code is skipped) |
| Next line, with "Ada" typed in the program's terminal | 16 |
| Next line | 17 |
| Go into | `total`, line 5 |
| Next line ×3 | 6, 7, 6 (`scores = int[3]`, `result = 3`) |
| Finish function | `main`, line 17 |
| Keep going | the program prints "Ada your total is 8" and exits |

Step filters skip `java.*`, `javax.*`, `jdk.*`, `sun.*` and `com.sun.*`.

## Ending a session

`stop`, `close` and `ctrlc` modes: Stop (disconnect, then Ctrl+C to the
program), closing the adapter's stdin, and Ctrl+C to the paused program each
ended the program with status 130 and left no Java process in the container,
within 0.5 s.
