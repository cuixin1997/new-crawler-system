"""Publish-only wire tests against a controlled AMQP peer; no live queue or notifications."""
import json
import pathlib
import socket
import struct
import subprocess
import tempfile
import threading
import unittest

ROOT = pathlib.Path(__file__).resolve().parents[1]


def short(v):
    b = v.encode()
    return bytes([len(b)]) + b


def long(v):
    return struct.pack('>I', len(v)) + v


def exact(s, n):
    result = b''
    while len(result) < n:
        chunk = s.recv(n - len(result))
        if not chunk:
            raise EOFError()
        result += chunk
    return result


def read_frame(s):
    t, ch, n = struct.unpack('>BHI', exact(s, 7))
    body = exact(s, n)
    assert exact(s, 1) == b'\xce'
    return t, ch, body


def method(s, ch, cls, mid, fields=b''):
    body = struct.pack('>HH', cls, mid) + fields
    s.sendall(struct.pack('>BHI', 1, ch, len(body)) + body + b'\xce')


class Peer:
    def __init__(self, mode, expected_id='fixture-message', accept_timeout=5):
        self.mode, self.error, self.body, self.headers = mode, None, b'', None
        self.expected_id = expected_id
        self.server = socket.socket()
        self.server.bind(('127.0.0.1', 0))
        self.server.listen(1)
        self.server.settimeout(accept_timeout)
        self.port = self.server.getsockname()[1]
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.thread.start()

    def expect(self, s, ch, cls, mid):
        t, actual, body = read_frame(s)
        assert (t, actual, body[:4]) == (1, ch, struct.pack('>HH', cls, mid))
        return body[4:]

    def run(self):
        try:
            with self.server, self.server.accept()[0] as s:
                s.settimeout(4)
                assert exact(s, 8) == b'AMQP\0\0\x09\x01'
                method(s, 0, 10, 10, b'\0\x09' + long(b'') + long(b'PLAIN') + long(b'en_US'))
                auth = self.expect(s, 0, 10, 11)
                assert b'\0fixture\0test-only' in auth
                method(s, 0, 10, 30, struct.pack('>HIH', 16, 4096, 60))
                tune = self.expect(s, 0, 10, 31)
                assert struct.unpack('>HIH', tune)[1] == 4096
                opened = self.expect(s, 0, 10, 40)
                assert opened.startswith(short('/'))
                method(s, 0, 10, 41, short(''))
                self.expect(s, 1, 20, 10)
                method(s, 1, 20, 11, long(b''))
                self.expect(s, 1, 85, 10)
                method(s, 1, 85, 11)
                if self.mode == 'check':
                    self.expect(s, 0, 10, 50)
                    return
                pub = self.expect(s, 1, 60, 40)
                assert pub == b'\0\0' + short('events') + short('captured') + b'\x01'
                typ, ch, head = read_frame(s)
                assert (typ, ch) == (2, 1)
                cls, weight, n, flags = struct.unpack('>HHQH', head[:14])
                assert (cls, weight, flags) == (60, 0, 0x90c0)
                props = head[14:]
                content_type = short('application/json')
                assert props.startswith(content_type + b'\x02')
                if self.expected_id:
                    assert props.startswith(content_type + b'\x02' + short(self.expected_id))
                while len(self.body) < n:
                    typ, ch, chunk = read_frame(s)
                    assert (typ, ch) == (3, 1)
                    assert len(chunk) <= 4088
                    self.body += chunk
                assert len(self.body) == n
                if self.mode == 'drop':
                    return
                if self.mode == 'return':
                    method(s, 1, 60, 50, struct.pack('>H', 312) + short('NO_ROUTE') + short('events') + short('captured'))
                    return
                if self.mode == 'nack':
                    method(s, 1, 60, 120, struct.pack('>QB', 1, 0))
                    return
                if self.mode == 'close':
                    method(s, 1, 20, 40, struct.pack('>H', 404) + short('not found') + struct.pack('>HH', 60, 40))
                    return
                if self.mode == 'oversize':
                    s.sendall(struct.pack('>BHI', 1, 1, 2**31))
                    return
                if self.mode == 'heartbeat':
                    s.sendall(struct.pack('>BHI', 8, 0, 0) + b'\xce')
                tag = 2 if self.mode == 'badtag' else 1
                method(s, 1, 60, 80, struct.pack('>QB', tag, 0))
                if self.mode != 'badtag':
                    self.expect(s, 0, 10, 50)
        except Exception as e:
            self.error = e

    def finish(self):
        self.thread.join(6)
        if self.thread.is_alive():
            raise AssertionError('peer did not finish')
        if self.error:
            raise self.error


class DeliveryTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.tmp = tempfile.TemporaryDirectory(prefix='collector-wire-')
        cls.dir = pathlib.Path(cls.tmp.name)
        source = cls.dir / 'Runner.java'
        source.write_text('''package api;
import java.util.*;
public class Runner {
 public static void main(String[] args) {
  try {
   if(args[0].equals("settings")){settings();return;}
   Map<String,Object> c=new LinkedHashMap<>();
   c.put("host","127.0.0.1");c.put("port",Integer.parseInt(args[0]));c.put("username","fixture");c.put("password","test-only");
   c.put("exchange","events");c.put("routingKey","captured");c.put("timeoutSeconds",2);
   if(args[1].equals("check"))RabbitPublisher.check(c);else RabbitPublisher.publish(c,"fixture-message",("{\\"body\\":\\""+"x".repeat(12000)+"\\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
   System.out.println("CONFIRMED");
  } catch(Exception e) {System.out.println("FAILED");System.exit(2);}
 }
 static void check(boolean value){if(!value)throw new AssertionError();}
 static void bad(Runnable work){try{work.run();}catch(framework.ApiException expected){return;}throw new AssertionError();}
 static void denied(Runnable work,int code){try{work.run();}catch(framework.ApiException expected){check(expected.ret==code);return;}throw new AssertionError();}
 @SuppressWarnings("unchecked") static void settings() throws Exception {
  CollectorSettings.save(framework.Json.write(Map.of("rabbit",Map.of("password","fixture-secret"),"ding",Map.of("webhook","https://oapi.dingtalk.com/robot/send?access_token=fixture-token","secret","fixture-sign"))));
  Map<String,Object> pub=CollectorSettings.publicConfig();String publicText=framework.Json.write(pub);
  check(!publicText.contains("fixture-secret")&&!publicText.contains("fixture-token")&&!publicText.contains("fixture-sign"));
  check(Boolean.TRUE.equals(((Map<String,Object>)pub.get("rabbit")).get("hasPassword")));
  CollectorSettings.save(publicText);
  check("fixture-secret".equals(((Map<String,Object>)CollectorSettings.snapshot().get("rabbit")).get("password")));
  Map<String,Object> rabbit=(Map<String,Object>)pub.get("rabbit");rabbit.put("clearPassword",true);CollectorSettings.save(framework.Json.write(pub));
  check("".equals(((Map<String,Object>)CollectorSettings.snapshot().get("rabbit")).get("password")));
  bad(()->CollectorSettings.save("{\\"rabbit\\":{\\"enabled\\":true}}"));
  bad(()->CollectorSettings.save("{\\"ding\\":{\\"webhook\\":\\"http://localhost/robot/send?access_token=x\\"}}"));
  bad(()->CollectorSettings.save("{\\"ding\\":{\\"webhook\\":\\"https://oapi.dingtalk.com/robot/send?access_token=x&other=y\\"}}"));
  bad(()->CollectorSettings.save("{\\"limits\\":[{\\"targetApp\\":\\"com.fixture.app\\",\\"timezone\\":\\"bad/timezone\\"}]}"));
  bad(()->CollectorSettings.save("{\\"limits\\":[{\\"targetApp\\":\\"com.fixture.app\\",\\"requestLimit\\":1,\\"restSeconds\\":0}]}"));
  bad(()->CollectorSettings.save("{\\"limits\\":[{\\"targetApp\\":\\"com.fixture.app\\"},{\\"targetApp\\":\\"com.fixture.app\\"}]}"));
  CollectorSettings.save("{\\"limits\\":[{\\"targetApp\\":\\"com.fixture.app\\",\\"requestLimit\\":5,\\"restSeconds\\":10,\\"dailyLimit\\":20}]}");
  check(((Number)CollectorSettings.runtimePolicy("com.fixture.app").get("dailyLimit")).intValue()==20);
  check(((Number)CollectorSettings.runtimePolicy("com.other.app").get("dailyLimit")).intValue()==0);
  denied(()->new Collector().get(),401);
  var users=framework.AuthManager.class.getDeclaredField("users");users.setAccessible(true);
  var user=new framework.AuthManager.User();user.username="fixture-admin";user.group="admin";((List<framework.AuthManager.User>)users.get(null)).add(user);
  class Request extends Collector {Request(){session=new framework.AuthManager.Session();session.username=user.username;}}
  check(new Request().get() instanceof Map<?,?>);user.group="worker";denied(()->new Request().get(),403);
  System.out.println("SETTINGS_OK");
 }
}''', encoding='utf-8')
        subprocess.run(['javac', '-encoding', 'UTF-8', '-cp', str(ROOT / 'out'), '-d', str(cls.dir),
                        str(ROOT / 'framework/ApiException.java'), str(ROOT / 'framework/Json.java'),
                        str(ROOT / 'api/CollectorSettings.java'), str(ROOT / 'api/RabbitPublisher.java'),
                        str(ROOT / 'api/Collector.java'), str(ROOT / 'api/CollectorDelivery.java'), str(source)], check=True, capture_output=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def peer(self, mode, success=False):
        p = Peer(mode)
        cp = __import__('os').pathsep.join([str(self.dir), str(ROOT / 'out')])
        r = subprocess.run(['java', '-cp', cp, 'api.Runner', str(p.port), mode], cwd=self.dir, capture_output=True, text=True, timeout=8)
        p.finish()
        self.assertEqual(r.returncode, 0 if success else 2, r.stderr)
        self.assertEqual(r.stdout.strip(), 'CONFIRMED' if success else 'FAILED')
        if mode != 'check':
            self.assertEqual(len(json.loads(p.body)['body']), 12000)

    def test_fragmented_persistent_message_confirm(self): self.peer('ack', True)
    def test_connect_only_does_not_publish(self): self.peer('check', True)
    def test_heartbeat_before_confirm(self): self.peer('heartbeat', True)
    def test_unroutable_is_failure(self): self.peer('return')
    def test_nack_is_failure(self): self.peer('nack')
    def test_lost_confirm_is_unknown_failure(self): self.peer('drop')
    def test_channel_error_is_failure(self): self.peer('close')
    def test_wrong_confirmation_tag(self): self.peer('badtag')
    def test_oversized_frame_rejected(self): self.peer('oversize')
    def test_settings_privacy_validation_and_admin(self):
        cp = __import__('os').pathsep.join([str(self.dir), str(ROOT / 'out')])
        r = subprocess.run(['java', '-cp', cp, 'api.Runner', 'settings'], cwd=self.dir, capture_output=True, text=True, timeout=8)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), 'SETTINGS_OK')


if __name__ == '__main__':
    unittest.main()
