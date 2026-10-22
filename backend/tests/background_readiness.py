"""Run the real launcher readiness block against an isolated 503/200 loopback server."""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import json
import os
import subprocess
import tempfile
import threading


def run_case(statuses, timeout=False):
    calls = []

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            calls.append(self.path)
            self.send_response(statuses[min(len(calls) - 1, len(statuses) - 1)])
            self.end_headers()
            self.wfile.write(b'isolated readiness fixture')

        def log_message(self, *args):
            pass

    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    source = (Path(__file__).resolve().parents[1] / 'start-background.ps1').read_text(encoding='utf-8')
    block = source[source.index('# Owning both ports'):]
    if timeout:
        block = block.replace('AddSeconds(30)', 'AddMilliseconds(100)')
    try:
        with tempfile.TemporaryDirectory(prefix='background-readiness-') as directory:
            script = Path(directory) / 'fixture.ps1'
            prefix = f"$ErrorActionPreference='Stop'\n$Port={server.server_port}\n$processId=0\n$existingProcess=$null\n$logDir='isolated-fixture'\n"
            script.write_text(prefix + block, encoding='utf-8-sig')
            shell = Path(os.environ['WINDIR']) / 'System32/WindowsPowerShell/v1.0/powershell.exe'
            result = subprocess.run([str(shell), '-NoProfile', '-NonInteractive', '-File', str(script)],
                                    capture_output=True, encoding='utf-8', errors='replace', timeout=10,
                                    creationflags=subprocess.CREATE_NO_WINDOW)
            return result, calls
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=2)


def main():
    result, calls = run_case([503, 503, 200])
    assert result.returncode == 0, result.stderr
    assert len(calls) == 3 and json.loads(result.stdout)['httpReady'] is True
    result, calls = run_case([403])
    assert result.returncode != 0 and len(calls) == 1
    result, calls = run_case([503], timeout=True)
    assert result.returncode != 0 and len(calls) <= 2
    print('PASS: launcher waits through 503 to 200, rejects 403, and bounds startup timeout; local fixture only')


if __name__ == '__main__':
    main()
