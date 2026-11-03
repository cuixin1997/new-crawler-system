"""Compile the release probe and exercise it against synthetic loopback HTTP only."""

from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import shutil
import subprocess
import tempfile
import threading
import unittest


SOURCE = Path(__file__).resolve().parents[2] / 'deploy' / 'linux' / 'HealthCheck.java'
ASSET = '/ui/assets/index-health-fixture.js'
DOCS = 'SYNTHETIC_DOCS_BODY_DO_NOT_LOG'
JAVASCRIPT = '/* SYNTHETIC_JAVASCRIPT_BODY_DO_NOT_LOG */'
ERROR_BODY = 'SYNTHETIC_ERROR_BODY_DO_NOT_LOG'
UI = '<!doctype html><div id="root"></div><script type="module" src="' + ASSET + '"></script>'


@contextmanager
def synthetic_http(routes):
    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            self.server.requests.append(self.path)
            status, content = routes.get(self.path, (404, ERROR_BODY))
            body = content.encode('utf-8')
            self.send_response(status)
            self.send_header('Content-Type', 'text/html; charset=utf-8')
            self.send_header('Content-Length', str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *_args):
            pass

    server = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    server.requests = []
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    try:
        yield server, f'http://127.0.0.1:{server.server_port}/'
    finally:
        server.shutdown()
        server.server_close()
        thread.join(timeout=5)
        if thread.is_alive():
            raise RuntimeError('Synthetic HTTP server did not stop')


def healthy_routes():
    return {'/docs': (200, DOCS), '/ui/': (200, UI), ASSET: (200, JAVASCRIPT)}


class ReleaseHealthCheckTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.java = shutil.which('java')
        javac = shutil.which('javac')
        if cls.java is None or javac is None:
            raise RuntimeError('JDK java and javac are required for release health-check tests')
        cls.classes = tempfile.TemporaryDirectory(prefix='crawler-release-healthcheck-')
        cls.addClassCleanup(cls.classes.cleanup)
        subprocess.run(
            [javac, '-encoding', 'UTF-8', '--release', '17', '-d', cls.classes.name, str(SOURCE)],
            check=True, capture_output=True, text=True, encoding='utf-8', timeout=30,
        )

    def run_probe(self, origin):
        result = subprocess.run(
            [self.java, '-cp', self.classes.name, 'release.HealthCheck', origin],
            check=False, capture_output=True, text=True, encoding='utf-8', timeout=10,
        )
        logs = result.stdout + result.stderr
        for forbidden in (origin, 'http://', 'https://', DOCS, UI, JAVASCRIPT, ERROR_BODY,
                          'synthetic-user', 'synthetic-password', 'synthetic-query-secret'):
            self.assertNotIn(forbidden, logs, 'Probe logs must contain neither origins nor response content')
        return result

    def assert_not_ready(self, result):
        self.assertEqual(result.returncode, 1)
        self.assertEqual(result.stdout, '')
        self.assertRegex(result.stderr.strip(), r'^NOT_READY: [A-Za-z]+Exception$')

    def test_all_200_with_built_ui_and_main_script_is_ready(self):
        with synthetic_http(healthy_routes()) as (server, origin):
            result = self.run_probe(origin)
            self.assertEqual(result.returncode, 0)
            self.assertEqual(result.stderr, '')
            self.assertEqual(result.stdout.strip(), 'READY: API documentation, UI and JavaScript are available')
            self.assertEqual(server.requests, ['/docs', '/ui/', ASSET])

    def test_docs_503_stops_before_ui_or_script_requests(self):
        routes = healthy_routes()
        routes['/docs'] = (503, ERROR_BODY)
        with synthetic_http(routes) as (server, origin):
            self.assert_not_ready(self.run_probe(origin))
            self.assertEqual(server.requests, ['/docs'])

    def test_ui_without_root_is_not_a_built_frontend(self):
        routes = healthy_routes()
        routes['/ui/'] = (200, '<script src="' + ASSET + '"></script>')
        with synthetic_http(routes) as (server, origin):
            self.assert_not_ready(self.run_probe(origin))
            self.assertEqual(server.requests, ['/docs', '/ui/'])

    def test_ui_without_main_script_is_not_a_built_frontend(self):
        routes = healthy_routes()
        routes['/ui/'] = (200, '<div id="root">Frontend has not been built</div>')
        with synthetic_http(routes) as (server, origin):
            self.assert_not_ready(self.run_probe(origin))
            self.assertEqual(server.requests, ['/docs', '/ui/'])

    def test_main_javascript_404_is_not_ready(self):
        routes = healthy_routes()
        routes[ASSET] = (404, ERROR_BODY)
        with synthetic_http(routes) as (server, origin):
            self.assert_not_ready(self.run_probe(origin))
            self.assertEqual(server.requests, ['/docs', '/ui/', ASSET])

    def test_origin_with_userinfo_is_rejected_without_network_or_sensitive_logs(self):
        with synthetic_http(healthy_routes()) as (server, origin):
            sensitive_origin = origin.replace('://', '://synthetic-user:synthetic-password@', 1)
            self.assert_not_ready(self.run_probe(sensitive_origin))
            self.assertEqual(server.requests, [])

    def test_origin_with_query_is_rejected_without_network_or_sensitive_logs(self):
        with synthetic_http(healthy_routes()) as (server, origin):
            self.assert_not_ready(self.run_probe(origin + '?token=synthetic-query-secret'))
            self.assertEqual(server.requests, [])


if __name__ == '__main__':
    unittest.main()
