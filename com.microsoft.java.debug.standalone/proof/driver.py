#!/usr/bin/env python3
"""Drive a Java debug adapter over DAP the way the IDE broker would, and
measure what a paused learner costs.

  driver.py <container> <option> <mode>
    option: a (java-debug in jdtls) | a-tuned (jdtls, small JVM) | b (this module, standalone)
    mode:   walk     -> stepped lines, variables, input, end
            measure  -> pause, then sample memory while paused
            first    -> time to the first paused line only
            stop     -> pause, then Stop (disconnect + Ctrl+C), check leftovers
            close    -> pause, then close the adapter's stdio, check leftovers
            ctrlc    -> pause, then Ctrl+C the program only, check leftovers
"""
import json, os, queue, subprocess, sys, threading, time

C, OPTION, MODE = sys.argv[1], sys.argv[2], sys.argv[3]
SAMPLE_SECONDS = int(os.environ.get('SAMPLE_SECONDS', '20'))
HERE = os.path.dirname(os.path.abspath(__file__))
PORT = 5005
DOCKER = ['sudo', '-n', 'docker']

JDWP = f'-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,quiet=y,address=127.0.0.1:{PORT}'

JDTLS_USUAL = ['-XX:+UseParallelGC', '-XX:GCTimeRatio=4', '-XX:AdaptiveSizePolicyWeight=90',
               '-Dsun.zip.disableMemoryMapping=true', '-Xmx1G', '-Xms100m', '-Xlog:disable']
JDTLS_TUNED = ['-XX:+UseSerialGC', '-Xmx256m', '-Xss512k', '-XX:TieredStopAtLevel=1', '-Xlog:disable']
SMALL_JVM = os.environ.get('SMALL_JVM', '-XX:+UseSerialGC -Xmx64m -Xss512k -XX:TieredStopAtLevel=1 '
                           '-XX:CICompilerCount=1 -XX:ReservedCodeCacheSize=16m -XX:MaxMetaspaceSize=64m '
                           '-Xshare:auto -XX:SharedArchiveFile=/tmp/jd.jsa').split()


def now():
    return time.monotonic()


class Stream:
    """Content-Length framed JSON over a process's stdio."""

    def __init__(self, argv, name):
        self.name = name
        self.proc = subprocess.Popen(argv, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                     stderr=open(f'/tmp/jd-{name}.err', 'wb'))
        self.seq = 0
        self.inbox = queue.Queue()
        self.responses = {}
        self.cv = threading.Condition()
        self.handlers = {}
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        out = self.proc.stdout
        while True:
            line = out.readline()
            if not line:
                self.inbox.put(None)
                return
            length = None
            while line.strip():
                if line.lower().startswith(b'content-length:'):
                    length = int(line.split(b':')[1])
                line = out.readline()
            body = json.loads(out.read(length))
            key = body.get('request_seq') if body.get('type') == 'response' else body.get('id') if 'method' not in body and 'id' in body else None
            if key is not None:
                with self.cv:
                    self.responses[key] = body
                    self.cv.notify_all()
            elif body.get('type') == 'request' or ('method' in body and 'id' in body):
                handler = self.handlers.get(body.get('command') or body.get('method'))
                if handler:
                    handler(self, body)
            else:
                self.inbox.put(body)

    def write(self, body):
        data = json.dumps(body).encode()
        self.proc.stdin.write(b'Content-Length: %d\r\n\r\n' % len(data) + data)
        self.proc.stdin.flush()

    def wait_response(self, seq, timeout=60):
        end = now() + timeout
        with self.cv:
            while seq not in self.responses:
                left = end - now()
                if left <= 0:
                    raise TimeoutError(f'{self.name}: no response to {seq}')
                self.cv.wait(left)
            return self.responses.pop(seq)

    def next_event(self, match, timeout=60):
        end = now() + timeout
        while True:
            left = end - now()
            if left <= 0:
                raise TimeoutError(f'{self.name}: no event {match.__code__.co_consts}')
            try:
                body = self.inbox.get(timeout=left)
            except queue.Empty:
                continue
            if body is None:
                raise EOFError(f'{self.name}: stream closed waiting for {match}')
            if match(body):
                return body


class Dap(Stream):
    def request(self, command, arguments=None, wait=True, timeout=60):
        self.seq += 1
        self.write({'seq': self.seq, 'type': 'request', 'command': command, 'arguments': arguments or {}})
        if not wait:
            return self.seq
        response = self.wait_response(self.seq, timeout)
        if not response.get('success'):
            raise RuntimeError(f'{command} failed: {response.get("message")} {response.get("body")}')
        return response.get('body') or {}

    def event(self, name, timeout=60):
        return self.next_event(lambda b: b.get('type') == 'event' and b.get('event') == name, timeout)


class Lsp(Stream):
    def request(self, method, params, timeout=180):
        self.seq += 1
        self.write({'jsonrpc': '2.0', 'id': self.seq, 'method': method, 'params': params})
        response = self.wait_response(self.seq, timeout)
        if 'error' in response:
            raise RuntimeError(f'{method}: {response["error"]}')
        return response.get('result')

    def notify(self, method, params):
        self.write({'jsonrpc': '2.0', 'method': method, 'params': params})


def exec_argv(*cmd, interactive=True):
    return DOCKER + ['exec'] + (['-i'] if interactive else []) + [C] + list(cmd)


def sh(cmd):
    return subprocess.run(exec_argv('sh', '-c', cmd, interactive=False), capture_output=True, text=True).stdout


def debugger_processes():
    """Java processes left in the container, by command line."""
    out = sh('for p in /proc/[0-9]*; do [ "${p#/proc/}" = "$$" ] && continue; c=$(tr "\\0" " " < $p/cmdline 2>/dev/null); '
             'case "$c" in *[j]ava[[:space:]]*) echo "$c";; esac; done')
    return [line for line in out.splitlines() if line.strip()]


class Program:
    """The learner's JVM, as the step script would start it in the terminal."""

    def __init__(self):
        self.proc = subprocess.Popen(
            exec_argv('java', JDWP, '-cp', '/workspace/.codersports-build', 'Main'),
            stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
        self.output = b''
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        while True:
            chunk = self.proc.stdout.read1(4096)
            if not chunk:
                return
            self.output += chunk

    def type(self, text):
        self.proc.stdin.write(text.encode())
        self.proc.stdin.flush()

    def ctrl_c(self):
        sh("for p in /proc/[0-9]*; do c=$(tr '\\0' ' ' < $p/cmdline 2>/dev/null); "
           "case \"$c\" in *jdwp*Main*) kill -INT ${p#/proc/};; esac; done")


def start_adapter():
    if OPTION in ('a', 'a-tuned'):
        flags = JDTLS_USUAL if OPTION == 'a' else JDTLS_TUNED
        sh('rm -rf /tmp/jdtls-config /tmp/jdtls-data && cp -r /lab/jdtls/config_linux /tmp/jdtls-config')
        launcher = sh('ls /lab/jdtls/plugins/org.eclipse.equinox.launcher_*.jar').strip()
        lsp = Lsp(exec_argv(
            '/lab/jre21/bin/java', '--add-modules=ALL-SYSTEM',
            '--add-opens', 'java.base/java.util=ALL-UNNAMED', '--add-opens', 'java.base/java.lang=ALL-UNNAMED',
            '-Declipse.application=org.eclipse.jdt.ls.core.id1', '-Dosgi.bundles.defaultStartLevel=4',
            '-Declipse.product=org.eclipse.jdt.ls.core.product', '-DDetectVMInstallationsJob.disabled=true',
            '-Djava.import.generatesMetadataFilesAtProjectRoot=false', '-Dfile.encoding=utf8', *flags,
            '-jar', launcher, '-configuration', '/tmp/jdtls-config', '-data', '/tmp/jdtls-data'), 'jdtls')
        # jdtls asks its client things; answer each with nothing.
        for method in ('workspace/configuration', 'client/registerCapability', 'window/workDoneProgress/create'):
            lsp.handlers[method] = lambda s, b: s.write({'jsonrpc': '2.0', 'id': b['id'], 'result': None})
        plugin = sh('ls /lab/vsix/extension/server/*.jar').strip()
        lsp.request('initialize', {
            'processId': None, 'rootUri': 'file:///workspace', 'capabilities': {},
            'initializationOptions': {'bundles': [plugin], 'settings': {'java': {'autobuild': {'enabled': False}}}},
        })
        lsp.notify('initialized', {})
        lsp.next_event(lambda b: b.get('method') == 'language/status' and b['params'].get('type') == 'ServiceReady', 300)
        port = lsp.request('workspace/executeCommand', {'command': 'vscode.java.startDebugSession', 'arguments': []})
        dap = Dap(exec_argv('bash', '-c', f'exec 3<>/dev/tcp/127.0.0.1/{port}; cat <&3 & exec cat >&3'), 'dap')
        return dap, lsp
    if OPTION == 'b':
        jar = '/lab/fork/com.microsoft.java.debug.standalone/target/java-debug-standalone.jar'
        return Dap(exec_argv('java', *SMALL_JVM, '-jar', jar), 'dap'), None
    raise SystemExit(f'unknown option {OPTION}')


def stopped_line(dap, thread):
    frames = dap.request('stackTrace', {'threadId': thread, 'startFrame': 0, 'levels': 20})['stackFrames']
    top = frames[0]
    return top['line'], top['name'], frames


def own_variables(dap, frame_id):
    scopes = dap.request('scopes', {'frameId': frame_id})['scopes']
    ref = scopes[0]['variablesReference']
    return {v['name']: v['value'] for v in dap.request('variables', {'variablesReference': ref})['variables']}


def main():
    t0 = now()
    program = Program()
    dap, lsp = start_adapter()
    dap.handlers['runInTerminal'] = lambda s, b: None
    dap.request('initialize', {'adapterID': 'java', 'clientID': 'cs', 'linesStartAt1': True,
                               'columnsStartAt1': True, 'pathFormat': 'path', 'supportsRunInTerminalRequest': False})
    attach = {'type': 'java', 'request': 'attach', 'hostName': '127.0.0.1', 'port': PORT, 'timeout': 10000,
              'sourcePaths': ['/workspace'], 'projectName': '', 'stopOnEntry': True, 'mainClass': 'Main',
              'stepFilters': {'skipClasses': ['java.*', 'javax.*', 'jdk.*', 'sun.*', 'com.sun.*'], 'skipSynthetics': True,
                              'skipStaticInitializers': True, 'skipConstructors': False}}
    dap.request('attach', attach)
    dap.event('initialized')
    if os.environ.get('FUNCTION_BREAKPOINT'):
        dap.request('setFunctionBreakpoints', {'breakpoints': [{'name': 'Main#main'}]})
    dap.request('configurationDone')
    stop = dap.event('stopped', 90)
    thread = stop['body']['threadId']
    first = now() - t0
    line, name, frames = stopped_line(dap, thread)
    result = {'option': OPTION, 'first_pause_s': round(first, 3), 'first_line': line, 'function': name}

    if MODE == 'measure':
        if os.environ.get('FUNCTION_BREAKPOINT'):
            dap.request('setFunctionBreakpoints', {'breakpoints': []})
        time.sleep(3)  # let the start-up settle
        out = subprocess.run([f'{HERE}/mem.sh', C, str(SAMPLE_SECONDS)], capture_output=True, text=True).stdout.split()
        result.update({'median_mib': float(out[0]), 'peak_mib': float(out[1]), 'samples': int(out[2])})

    if MODE == 'walk':
        if os.environ.get('FUNCTION_BREAKPOINT'):
            dap.request('setFunctionBreakpoints', {'breakpoints': []})
        lines = [line]
        variables = {}

        def step(command, answer=None):
            dap.request(command, {'threadId': thread})
            if answer:
                time.sleep(0.5)
                program.type(answer)
            body = dap.next_event(lambda b: b.get('event') in ('stopped', 'terminated', 'exited'), 30)
            if body['event'] != 'stopped':
                lines.append(body['event'])
                return None
            got, fn, frames = stopped_line(dap, thread)
            lines.append(f'{command}->{fn}:{got}')
            return frames

        step('next')                       # 13 -> 14
        step('stepIn')                     # Go into System.out.print -> 15
        step('next', 'Ada\n')              # nextLine answered in the terminal -> 16
        step('next')                       # -> 17
        step('stepIn')                     # Go into total(scores) -> 5
        step('next')                       # -> 6
        step('next')                       # -> 7
        frames = step('next')              # -> 6 (score = 3, result = 3)
        variables['total@6'] = own_variables(dap, frames[0]['id'])
        step('stepOut')                    # Finish function -> back in main
        dap.request('continue', {'threadId': thread})
        ends = [dap.next_event(lambda b: b.get('event') in ('terminated', 'exited'), 30)['event']]
        time.sleep(1)
        result.update({'lines': lines, 'variables': variables, 'end': ends,
                       'program_output': program.output.decode(errors='replace')})

    if MODE in ('stop', 'close', 'ctrlc'):
        before = debugger_processes()
        if MODE == 'stop':
            # The broker's Stop: disconnect, then Ctrl+C the program.
            dap.request('disconnect', {'terminateDebuggee': True}, wait=False)
            time.sleep(0.5)
            program.ctrl_c()
        elif MODE == 'close':
            # The browser socket closed: the broker drops the adapter's stdio, then ends the program.
            dap.proc.stdin.close()
            time.sleep(1)
            program.ctrl_c()
        else:
            program.ctrl_c()
            try:
                dap.next_event(lambda b: b.get('event') in ('terminated', 'exited'), 10)
            except Exception as error:
                result['ctrlc_event'] = str(error)
            dap.request('disconnect', {}, wait=False)
            dap.proc.stdin.close()
        deadline = now() + 10
        left = debugger_processes()
        while left and now() < deadline:
            time.sleep(0.25)
            left = debugger_processes()
        result.update({'before': len(before), 'left': left, 'ended_in_s': round(10 - (deadline - now()), 2),
                       'program_exit': program.proc.wait(5)})

    for proc in (dap.proc, lsp and lsp.proc, program.proc):
        if proc and proc.poll() is None:
            proc.kill()
    print(json.dumps(result))


if __name__ == '__main__':
    main()
