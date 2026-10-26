"""Synthetic AMQP recovery checks. No sockets, real credentials, or SQL services."""
from __future__ import annotations

import copy
from pathlib import Path
import sys
import threading
import types
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
sys.path.insert(0, str(Path(__file__).resolve().parent))
import core
import xhs_store
from test_xhs_store import CONFIG, QUEUE, Store, message
from xhs_fixtures import Connection


class ChannelClosedByBroker(Exception):
    def __init__(self, code):
        self.reply_code = code
        super().__init__(code, "synthetic broker channel closure")


class WorkerRecoveryTests(unittest.TestCase):
    def setUp(self):
        self.events = []
        self.connection = Connection(self.events)
        self.store = Store(self.connection)
        self.addCleanup(self.connection.db.close)
        self.worker = xhs_store.XhsWorker({}, {}, copy.deepcopy(CONFIG), [QUEUE], self.events.append)
        self.yield_event = threading.Event()

    def pump(self, **_):
        self.yield_event.wait(.001)

    def run_worker(self, connection_factory):
        self.store._conn = self.connection
        with patch.object(xhs_store, "XhsStore", return_value=self.store), \
             patch.object(core, "_rabbit_connection", side_effect=connection_factory), \
             patch.object(self.worker._stop, "wait", return_value=False):
            self.worker._run()

    def fake_connection(self, channel_factory, pump=None):
        return types.SimpleNamespace(channel=channel_factory,
                                     process_data_events=pump or self.pump,
                                     close=lambda: self.events.append("mq_closed"))

    def one_message_channel(self, body, *, nack_error=False, ack_error=False):
        current = [body]
        def get(**kwargs):
            self.events.append(("get", kwargs["queue"]))
            if current:
                return types.SimpleNamespace(delivery_tag=9), None, current.pop()
            self.worker.stop()
            return None, None, None
        def nack(**kwargs):
            self.events.append(("nack", kwargs))
            if nack_error:
                raise RuntimeError("synthetic connection loss while requeueing")
            self.worker.stop()
        def ack(**kwargs):
            self.events.append(("ack", kwargs))
            if ack_error:
                raise RuntimeError("synthetic connection loss after commit")
            self.worker.stop()
        return types.SimpleNamespace(basic_qos=lambda **_: None, basic_get=get,
                                     basic_ack=ack, basic_nack=nack)

    def test_redelivered_same_message_counts_one_failure_and_three_failed_deliveries(self):
        invalid = message("same-id-recovery-fixture")
        invalid["targetApp"] = "fixture.unsupported"
        for body in (core._encoded(invalid), b"synthetic invalid JSON"):
            with self.subTest(valid_message_id=body.startswith(b"{")):
                self.connection.db.execute("DELETE FROM _xhs_ingest_inbox")
                self.connection.db.commit()
                self.worker = xhs_store.XhsWorker({}, {}, copy.deepcopy(CONFIG), [QUEUE], self.events.append)
                connections = []
                def connect(_):
                    channel = self.one_message_channel(body, nack_error=True)
                    connections.append(channel)
                    return self.fake_connection(lambda: channel)
                with patch.object(self.store, "record_failure", wraps=self.store.record_failure) as persist:
                    self.run_worker(connect)
                self.assertEqual(len(connections), 3)
                self.assertEqual(self.worker.stats["failed"], 1)
                self.assertEqual(self.worker.stats["failed_attempts"], 3)
                self.assertEqual(len(self.connection.rows("_xhs_ingest_inbox")), 1)
                self.assertEqual(persist.call_count, 3)

    def test_missing_or_forbidden_queue_is_paused_without_blocking_healthy_queue(self):
        for code in (403, 404):
            with self.subTest(reply_code=code):
                self.store._conn = self.connection
                self.worker = xhs_store.XhsWorker({}, {}, copy.deepcopy(CONFIG), ["bad_queue", QUEUE], self.events.append)
                visited, channels = [], []
                body = core._encoded(message("healthy-after-queue-error-" + str(code)))
                def channel_factory():
                    def get(**kwargs):
                        queue = kwargs["queue"]
                        visited.append(queue)
                        if queue == "bad_queue":
                            raise ChannelClosedByBroker(code)
                        return types.SimpleNamespace(delivery_tag=11), None, body
                    def ack(**_): self.worker.stop()
                    channel = types.SimpleNamespace(basic_qos=lambda **_: None, basic_get=get,
                                                    basic_ack=ack, basic_nack=lambda **_: self.fail("unexpected NACK"))
                    channels.append(channel)
                    return channel
                connection = self.fake_connection(channel_factory)
                with patch.object(core, "_rabbit_connection", return_value=connection) as connect, \
                     patch.object(xhs_store, "XhsStore", return_value=self.store):
                    self.worker._run()
                self.assertEqual(visited, ["bad_queue", QUEUE])
                self.assertEqual(len(channels), 2)
                self.assertEqual(connect.call_count, 1)
                self.assertEqual(self.worker.stats["imported"], 1)
                self.assertEqual(self.worker.stats["failed"], 0)
                self.assertEqual(self.worker.stats["failed_attempts"], 0)
                failure = [item for item in self.events if isinstance(item, dict) and item.get("phase") == "queue"][-1]
                self.assertEqual((failure["queue"], failure["outcome"], failure["database_outcome"]),
                                 ("bad_queue", "not_started", "not_written"))

    def test_network_get_errors_remain_bounded_connection_retries(self):
        attempts = []
        def connect(_):
            attempts.append(True)
            def get(**_): raise RuntimeError("synthetic connection error")
            channel = types.SimpleNamespace(basic_qos=lambda **_: None, basic_get=get)
            return self.fake_connection(lambda: channel)
        self.run_worker(connect)
        self.assertEqual(len(attempts), 3)
        self.assertEqual(self.worker.stats["failed"], 0)
        self.assertEqual(self.worker.stats["failed_attempts"], 0)
        self.assertEqual(self.connection.rows("_xhs_ingest_inbox"), [])

    def test_failure_bookkeeping_pumps_heartbeats_and_records_only_once(self):
        for parse_failure in (False, True):
            with self.subTest(parse_failure=parse_failure):
                self.worker = xhs_store.XhsWorker({}, {}, copy.deepcopy(CONFIG), [QUEUE], self.events.append)
                started, release = threading.Event(), threading.Event()
                original = self.store.record_failure
                def slow_record(*args, **kwargs):
                    started.set()
                    if not release.wait(3):
                        raise AssertionError("AMQP heartbeat did not run during failure persistence")
                    return original(*args, **kwargs)
                def pump(**_):
                    if started.is_set() and not release.is_set():
                        self.events.append("heartbeat_during_failure")
                        release.set()
                    self.pump()
                body = b"not-json" if parse_failure else core._encoded(message("failed-write-fixture"))
                if not parse_failure:
                    self.connection.fail_table = "xhs_note_source"
                channel = self.one_message_channel(body)
                before = len(self.events)
                with patch.object(self.store, "record_failure", side_effect=slow_record) as persist:
                    self.run_worker(lambda _: self.fake_connection(lambda: channel, pump))
                self.assertTrue(release.is_set())
                self.assertEqual(persist.call_count, 1)
                current = self.events[before:]
                heartbeat = current.index("heartbeat_during_failure")
                nack = next(i for i, item in enumerate(current) if isinstance(item, tuple) and item[0] == "nack")
                self.assertLess(heartbeat, nack)
                self.assertFalse(any(isinstance(item, tuple) and item[0] == "ack" for item in current))

    def test_ack_error_does_not_run_failure_persistence_over_success(self):
        channel = self.one_message_channel(core._encoded(message("committed-ack-loss")), ack_error=True)
        with patch.object(self.store, "record_failure", wraps=self.store.record_failure) as persist:
            self.run_worker(lambda _: self.fake_connection(lambda: channel))
        persist.assert_not_called()
        self.assertEqual(self.connection.rows("_xhs_ingest_inbox")[0]["status"], "imported")
        failure = next(item for item in self.events if isinstance(item, dict) and item.get("type") == "failed")
        self.assertEqual(failure["database_outcome"], "committed")

    def test_link_failure_while_database_finishes_keeps_true_committed_outcome(self):
        started, release = threading.Event(), threading.Event()
        original = self.store.import_message
        def delayed_import(*args, **kwargs):
            started.set()
            if not release.wait(3): raise AssertionError("fixture was not released")
            return original(*args, **kwargs)
        def broken_pump(**_):
            if started.is_set():
                release.set()
                raise RuntimeError("synthetic transport interruption")
            self.pump()
        channel = self.one_message_channel(core._encoded(message("commit-during-link-loss")))
        with patch.object(self.store, "import_message", side_effect=delayed_import), \
             patch.object(self.store, "record_failure", wraps=self.store.record_failure) as persist:
            self.run_worker(lambda _: self.fake_connection(lambda: channel, broken_pump))
        persist.assert_not_called()
        failure = next(item for item in self.events if isinstance(item, dict) and item.get("type") == "failed")
        self.assertEqual(failure["database_outcome"], "committed")
        self.assertEqual(self.connection.rows("_xhs_ingest_inbox")[0]["status"], "imported")


if __name__ == "__main__":
    unittest.main()
