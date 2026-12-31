#!/usr/bin/env python3
"""Line stops through the standalone adapter, in a running container.

  stops.py <container>

The container holds the jar at /lab/java-debug-standalone.jar and this folder's
stops/ program compiled with `javac -g` into /workspace/.step. It plants what
an earlier run of an edited program leaves behind: older class files of the same
names in the workspace, on the class path and off it, and an empty one.
"""
import json
import queue
import subprocess
import sys
import threading

CONTAINER = sys.argv[1]
PORT = 5005
JDWP = f'-agentlib:jdwp=transport=dt_socket,server=y,suspend=y,quiet=y,address=127.0.0.1:{PORT}'
STOPS = {'Main.java': [5, 11, 13, 17, 22, 25, 35, 43], 'shapes/Circle.java': [6], 'Spare.java': [3]}


def exec_argv(*cmd):
    return ['podman', 'exec', '-i', '-w', '/workspace', CONTAINER, *cmd]


class Dap:
    def __init__(self):
        self.proc = subprocess.Popen(exec_argv('java', '-Xmx64m', '-XX:+UseSerialGC', '-jar',
                                               '/lab/java-debug-standalone.jar'),
                                     stdin=subprocess.PIPE, stdout=subprocess.PIPE)
        self.seq = 0
        self.inbox = queue.Queue()
        self.events = []
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        out = self.proc.stdout
        while True:
            line = out.readline()
            if not line:
                return
            length = None
            while line.strip():
                if line.lower().startswith(b'content-length:'):
                    length = int(line.split(b':')[1])
                line = out.readline()
            self.inbox.put(json.loads(out.read(length)))

    def request(self, command, arguments=None):
        self.seq += 1
        data = json.dumps({'seq': self.seq, 'type': 'request', 'command': command,
                           'arguments': arguments or {}}).encode()
        self.proc.stdin.write(b'Content-Length: %d\r\n\r\n' % len(data) + data)
        self.proc.stdin.flush()
        while True:
            message = self.inbox.get(timeout=60)
            if message.get('type') == 'response' and message.get('request_seq') == self.seq:
                if not message.get('success'):
                    raise RuntimeError(f'{command}: {message.get("message")}')
                return message.get('body') or {}
            self.events.append(message)

    def event(self, *names):
        while True:
            for i, message in enumerate(self.events):
                if message.get('event') in names:
                    return self.events.pop(i)
            self.events.append(self.inbox.get(timeout=60))


# Main.java as it was before lines were added: the same class on other lines.
STALE = ('mkdir -p old target/classes && printf "%s\n" "public class Main {" '
         '"  public static void main(String[] a) {}" "}" > old/Main.java && '
         'for d in . a b c d e f g h target/classes; do mkdir -p $d && javac -g -d $d old/Main.java; done && : > Empty.class')
subprocess.run(exec_argv('sh', '-c', STALE), check=True)
program = subprocess.Popen(exec_argv('java', JDWP, '-cp', '.step:.', 'Main'), stdout=subprocess.PIPE, text=True)
dap = Dap()
capabilities = dap.request('initialize', {'adapterID': 'java', 'linesStartAt1': True, 'pathFormat': 'path'})
dap.request('attach', {'hostName': '127.0.0.1', 'port': PORT, 'timeout': 10000, 'sourcePaths': ['/workspace']})
dap.event('initialized')
placed = {}
for path, lines in STOPS.items():
    answers = dap.request('setBreakpoints', {'source': {'path': f'/workspace/{path}'},
                                             'breakpoints': [{'line': n} for n in lines]})['breakpoints']
    placed[path] = {n: a.get('message') or a.get('line') for n, a in zip(lines, answers)}
dap.request('configurationDone')
hits = []
while True:
    event = dap.event('stopped', 'terminated', 'exited')
    if event['event'] != 'stopped':
        break
    thread = event['body']['threadId']
    top = dap.request('stackTrace', {'threadId': thread, 'startFrame': 0, 'levels': 1})['stackFrames'][0]
    hits.append(f"{top['source']['path'].removeprefix('/workspace/')}:{top['line']}")
    dap.request('continue', {'threadId': thread})
output = program.communicate(timeout=30)[0]
print(json.dumps({'supportsLineStops': capabilities.get('supportsLineStops'), 'placed': placed,
                  'hits': hits, 'output': output.split('\n')}))
