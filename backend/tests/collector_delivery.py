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
    def __init__(self, mode, expected_id='fixture-message', accept_timeout=5, queue_name=None, exchange_name=None):
        self.mode, self.error, self.body, self.headers = mode, None, b'', None
        self.expected_id = expected_id
        self.queue_name, self.declared = queue_name, False
        self.exchange_name, self.exchange_declared, self.bound = exchange_name, False, False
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
                if self.exchange_name:
                    declaration = self.expect(s, 1, 40, 10)
                    assert declaration == b'\0\0' + short(self.exchange_name) + short('direct') + b'\x02' + long(b'')
                    self.exchange_declared = True
                    if self.mode == 'exchange_error':
                        method(s, 1, 20, 40, struct.pack('>H', 406) + short('inequivalent exchange') + struct.pack('>HH', 40, 10))
                        return
                    method(s, 1, 40, 11)
                if self.queue_name:
                    declaration = self.expect(s, 1, 50, 10)
                    assert declaration == b'\0\0' + short(self.queue_name) + b'\x02' + long(b'')
                    self.declared = True
                    if self.mode == 'declare_error':
                        method(s, 1, 20, 40, struct.pack('>H', 406) + short('inequivalent durable') + struct.pack('>HH', 50, 10))
                        return
                    returned = 'wrong_queue' if self.mode == 'declare_mismatch' else self.queue_name
                    method(s, 1, 50, 11, short(returned) + struct.pack('>II', 0, 0))
                    if self.mode == 'declare_mismatch':
                        return
                    if self.exchange_name:
                        binding = self.expect(s, 1, 50, 20)
                        assert binding == b'\0\0' + short(self.queue_name) + short(self.exchange_name) + short(self.queue_name) + b'\0' + long(b'')
                        self.bound = True
                        if self.mode == 'bind_error':
                            method(s, 1, 20, 40, struct.pack('>H', 403) + short('binding denied') + struct.pack('>HH', 50, 20))
                            return
                        method(s, 1, 50, 21)
                pub = self.expect(s, 1, 60, 40)
                assert pub == b'\0\0' + short(self.exchange_name or ('' if self.queue_name else 'events')) + short(self.queue_name or 'captured') + b'\x01'
                typ, ch, head = read_frame(s)
                assert (typ, ch) == (2, 1)
                cls, weight, n, flags = struct.unpack('>HHQH', head[:14])
                assert (cls, weight, flags) == (60, 0, 0x90c0)
                props = head[14:]
                content_type = short('application/json')
                assert props.startswith(content_type + b'\x02')
                if self.expected_id:
                    assert props.startswith(content_type + b'\x02' + short(self.expected_id))
                chunks, received = [], 0
                while received < n:
                    typ, ch, chunk = read_frame(s)
                    assert (typ, ch) == (3, 1)
                    assert len(chunk) <= 4088
                    chunks.append(chunk)
                    received += len(chunk)
                self.body = b''.join(chunks)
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
   if(args[0].equals("names")){names();return;}
   if(args[0].equals("message_limit")){
    check(RabbitPublisher.MAX_MESSAGE_BYTES==64*1024*1024);
    try{RabbitPublisher.publish(Map.of(),"fixture-message",new byte[RabbitPublisher.MAX_MESSAGE_BYTES+1]);throw new AssertionError();}
    catch(java.io.IOException expected){check(expected.getMessage().equals("消息超过64MiB信封上限"));}
    // Exactly the envelope cap passes validation and reaches configuration validation.
    try{RabbitPublisher.publish(Map.of(),"fixture-message",new byte[RabbitPublisher.MAX_MESSAGE_BYTES]);throw new AssertionError();}
    catch(java.io.IOException expected){check(expected.getMessage().equals("RabbitMQ未配置"));}
    System.out.println("LIMIT_OK");return;
   }
   Map<String,Object> c=new LinkedHashMap<>();
   c.put("host","127.0.0.1");c.put("port",Integer.parseInt(args[0]));c.put("username","fixture");c.put("password","test-only");
   c.put("exchange","events");c.put("routingKey","captured");c.put("timeoutSeconds",2);
   if(args.length>2){c.put("declareQueue",args[2]);c.put("exchange","");c.put("routingKey",args[2]);}
   if(args.length>3){c.put("declareExchange",args[3]);c.put("exchange",args[3]);}
   if(args[1].startsWith("large_")){
    c.put("enabled",true);c.put("timeoutSeconds",30);CollectorSettings.save(framework.Json.write(Map.of("rabbit",c)));
    int max=20*1024*1024;String raw;
    if(args[1].equals("large_unicode"))raw="{\\\"v\\\":\\\""+"汉".repeat((max-8)/3)+"\\\"}";
    else if(args[1].equals("large_escaped"))raw="{\\\"v\\\":\\\""+"\\\\b".repeat((max-8)/2)+"\\\"}";
    else raw="{\\\"v\\\":\\\""+"x".repeat(max-8)+"\\\"}";
    check(raw.getBytes(java.nio.charset.StandardCharsets.UTF_8).length==max);
    Map<String,Object> envelope=new LinkedHashMap<>();envelope.put("messageId","fixture-message");envelope.put("data",framework.Json.read(raw));
    envelope.put("deliveryRoute",CollectorDelivery.route(""));
    check(Boolean.TRUE.equals(CollectorDelivery.publish(envelope).get("confirmed")));
    System.out.println("CONFIRMED");return;
   }
   if(args[1].equals("delivery")){
    c.put("enabled",true);c.put("queueMode","url");c.put("queuePrefix","");c.remove("declareQueue");
    CollectorSettings.save(framework.Json.write(Map.of("rabbit",c)));
    Map<String,Object> route=CollectorDelivery.route("https://api.example.com/v1/detail?access_token=fixture-query-secret#fragment","com.xingin.xhs");
    check(route.get("queueName").equals("api_example_com_v1_detail"));
    check(route.get("endpoint").equals("api.example.com/v1/detail"));
    check(route.get("exchange").equals("com_xingin_xhs"));
    c.put("queueMode","fixed");c.put("exchange","changed");c.put("routingKey","changed");c.put("queuePrefix","changed");
    CollectorSettings.save(framework.Json.write(Map.of("rabbit",c)));
    Map<String,Object> reply=CollectorDelivery.publish(Map.of("messageId","fixture-message","body","x".repeat(12000),"deliveryRoute",route));
    check(Boolean.TRUE.equals(reply.get("confirmed")));check("api_example_com_v1_detail".equals(reply.get("queueName")));check("com_xingin_xhs".equals(reply.get("exchangeName")));
    System.out.println("CONFIRMED");return;
   }
   if(args[1].equals("legacy_delivery")){
    c.put("enabled",true);c.put("queueMode","url");c.remove("declareQueue");
    CollectorSettings.save(framework.Json.write(Map.of("rabbit",c)));
    Map<String,Object> old=Map.of("mode","url","queueName","api_example_com_v1_detail","exchange","","routingKey","api_example_com_v1_detail","endpoint","api.example.com/v1/detail");
    Map<String,Object> reply=CollectorDelivery.publish(Map.of("messageId","fixture-message","body","x".repeat(12000),"targetApp","com.changed.app","deliveryRoute",old));
    check(Boolean.TRUE.equals(reply.get("confirmed")));check("".equals(reply.get("exchangeName")));
    System.out.println("CONFIRMED");return;
   }
   if(args[1].equals("check"))RabbitPublisher.check(c);else RabbitPublisher.publish(c,"fixture-message",("{\\"body\\":\\""+"x".repeat(12000)+"\\"}").getBytes(java.nio.charset.StandardCharsets.UTF_8));
   System.out.println("CONFIRMED");
  } catch(Exception e) {System.out.println("FAILED");System.exit(2);}
 }
 static void check(boolean value){if(!value)throw new AssertionError();}
 static void bad(Runnable work){try{work.run();}catch(framework.ApiException expected){return;}throw new AssertionError();}
 static void denied(Runnable work,int code){try{work.run();}catch(framework.ApiException expected){check(expected.ret==code);return;}throw new AssertionError();}
 static void names(){
  check(QueueNames.name("https://api.example.com/v1/detail?q=1#x","").equals("api_example_com_v1_detail"));
  check(QueueNames.name("https://API.Example.com:443/v1/detail?q=2","").equals("api_example_com_v1_detail"));
  check(QueueNames.name("http://api.example.com:80/v1/detail","").equals("api_example_com_v1_detail"));
  check(QueueNames.name("http://api.example.com:8080/v1/detail","").equals("api_example_com_8080_v1_detail"));
  check(QueueNames.name("https://api.example.com/v1/detail","prod").equals("prod_api_example_com_v1_detail"));
  check(QueueNames.name("https://api.example.com/v1/detail","prod_").equals("prod_api_example_com_v1_detail"));
  check(QueueNames.name("https://api.example.com/a-b/c.d","").equals("api_example_com_a_b_c_d"));
  check(QueueNames.name("https://api.example.com/v1%2Fdetail","").equals("api_example_com_v1_2Fdetail"));
  check(QueueNames.name("https://api.example.com","").equals("api_example_com"));
  check(QueueNames.name("https://api.example.com/"+"a".repeat(1000),"").length()==255);
  check(QueueNames.name("https://api.example.com/"+"a".repeat(1000),"prod").equals(QueueNames.name("https://api.example.com/"+"a".repeat(1000),"prod_")));
  check(!QueueNames.name("https://api.example.com/"+"a".repeat(1000),"").equals(QueueNames.name("https://api.example.com/"+"a".repeat(999)+"b","")));
  bad(()->QueueNames.name("https://user:password@api.example.com/x",""));
  bad(()->QueueNames.name("file:///etc/passwd",""));
  bad(()->QueueNames.name("https://api.example.com:99999/x",""));
  bad(()->QueueNames.name("api.example.com/x",""));
  bad(()->QueueNames.name("https://api.example.com/x","bad-prefix"));
  bad(()->QueueNames.endpoint("\\n"));bad(()->QueueNames.endpoint(" "));bad(()->QueueNames.endpoint("https://api.example.com/x\\n"));
  bad(()->QueueNames.endpoint("https://api.example.com/x"+(char)0x85));
  check(QueueNames.endpoint("").isEmpty());
  check(QueueNames.exchange("com.xingin.xhs").equals("com_xingin_xhs"));
  check(QueueNames.exchange("com.example/test-app").equals("com_example_test_app"));
  bad(()->QueueNames.exchange(""));bad(()->QueueNames.exchange("..."));bad(()->QueueNames.exchange("com.example app"));
  System.out.println("NAMES_OK");
 }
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
  bad(()->CollectorSettings.save("{\\"rabbit\\":{\\"queueMode\\":\\"bad\\"}}"));
  bad(()->CollectorSettings.save("{\\"rabbit\\":{\\"queuePrefix\\":\\"bad-prefix\\"}}"));
  CollectorSettings.save("{\\"rabbit\\":{\\"enabled\\":true,\\"host\\":\\"127.0.0.1\\",\\"username\\":\\"fixture\\",\\"queueMode\\":\\"url\\"}}");
  Map<String,Object> appRoute=CollectorDelivery.route("https://api.example.com/v1/detail?token=fixture","com.first.app");
  check(appRoute.get("queueName").equals("api_example_com_v1_detail"));check(appRoute.get("exchange").equals("com_first_app"));
  Map<String,Object> secondRoute=CollectorDelivery.route("https://api.example.com/v1/detail?token=other","com.second.app");
  check(appRoute.get("queueName").equals(secondRoute.get("queueName")));check(!appRoute.get("exchange").equals(secondRoute.get("exchange")));
  bad(()->CollectorDelivery.route("https://api.example.com/v1/detail",""));
  bad(()->CollectorDelivery.route(""));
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
                        str(ROOT / 'api/QueueNames.java'),
                        str(ROOT / 'api/Collector.java'), str(ROOT / 'api/CollectorDelivery.java'), str(source)], check=True, capture_output=True)

    @classmethod
    def tearDownClass(cls):
        cls.tmp.cleanup()

    def peer(self, mode, success=False, queue=None, exchange=None):
        p = Peer(mode, queue_name=queue, exchange_name=exchange)
        cp = __import__('os').pathsep.join([str(self.dir), str(ROOT / 'out')])
        r = subprocess.run(['java', '-cp', cp, 'api.Runner', str(p.port), mode, *([queue] if queue else []), *([exchange] if exchange else [])], cwd=self.dir, capture_output=True, text=True, timeout=8)
        p.finish()
        self.assertEqual(r.returncode, 0 if success else 2, r.stderr)
        self.assertEqual(r.stdout.strip(), 'CONFIRMED' if success else 'FAILED')
        if mode not in ('check', 'declare_error', 'declare_mismatch', 'exchange_error', 'bind_error'):
            self.assertEqual(len(json.loads(p.body)['body']), 12000)
        self.assertEqual(p.declared, bool(queue) and mode != 'exchange_error')
        self.assertEqual(p.exchange_declared, bool(exchange))
        self.assertEqual(p.bound, bool(exchange) and mode not in ('exchange_error','declare_error','declare_mismatch'))
        self.assertNotIn(b'fixture-query-secret', p.body)

    def test_fragmented_persistent_message_confirm(self): self.peer('ack', True)
    def test_connect_only_does_not_publish(self): self.peer('check', True)
    def test_heartbeat_before_confirm(self): self.peer('heartbeat', True)
    def test_unroutable_is_failure(self): self.peer('return')
    def test_nack_is_failure(self): self.peer('nack')
    def test_lost_confirm_is_unknown_failure(self): self.peer('drop')
    def test_channel_error_is_failure(self): self.peer('close')
    def test_wrong_confirmation_tag(self): self.peer('badtag')
    def test_oversized_frame_rejected(self): self.peer('oversize')
    def test_durable_automatic_queue_confirm(self): self.peer('ack', True, 'api_example_com_v1_detail')
    def test_queue_declaration_failure_never_publishes(self): self.peer('declare_error', False, 'api_example_com_v1_detail')
    def test_queue_declaration_mismatch_rejected(self): self.peer('declare_mismatch', False, 'api_example_com_v1_detail')
    def test_auto_queue_lost_confirm_is_failure(self): self.peer('drop', False, 'api_example_com_v1_detail')
    def test_frozen_route_survives_config_change(self): self.peer('delivery', True, 'api_example_com_v1_detail', 'com_xingin_xhs')
    def test_legacy_default_route_stays_default(self): self.peer('legacy_delivery', True, 'api_example_com_v1_detail')
    def test_app_direct_exchange_queue_and_bind_confirm(self): self.peer('ack', True, 'api_example_com_v1_detail', 'com_xingin_xhs')
    def test_exchange_declaration_failure_never_publishes(self): self.peer('exchange_error', False, 'api_example_com_v1_detail', 'com_xingin_xhs')
    def test_binding_failure_never_publishes(self): self.peer('bind_error', False, 'api_example_com_v1_detail', 'com_xingin_xhs')
    def test_queue_failure_after_exchange_never_publishes(self): self.peer('declare_error', False, 'api_example_com_v1_detail', 'com_xingin_xhs')
    def test_app_exchange_lost_confirm_is_failure(self): self.peer('drop', False, 'api_example_com_v1_detail', 'com_xingin_xhs')
    def test_endpoint_names_and_boundaries(self):
        cp = __import__('os').pathsep.join([str(self.dir), str(ROOT / 'out')])
        r = subprocess.run(['java', '-cp', cp, 'api.Runner', 'names'], cwd=self.dir, capture_output=True, text=True, timeout=8)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), 'NAMES_OK')
    def test_settings_privacy_validation_and_admin(self):
        cp = __import__('os').pathsep.join([str(self.dir), str(ROOT / 'out')])
        r = subprocess.run(['java', '-cp', cp, 'api.Runner', 'settings'], cwd=self.dir, capture_output=True, text=True, timeout=8)
        self.assertEqual(r.returncode, 0, r.stderr)
        self.assertEqual(r.stdout.strip(), 'SETTINGS_OK')

    def test_large_json_data_survives_wire_fragmentation(self):
        cp = __import__('os').pathsep.join([str(self.dir), str(ROOT / 'out')])
        maximum = 20 * 1024 * 1024
        for mode in ('large_ascii', 'large_unicode', 'large_escaped'):
            with self.subTest(mode=mode):
                peer = Peer('ack', accept_timeout=120)
                result = subprocess.run(['java', '-Xmx1g', '-cp', cp, 'api.Runner', str(peer.port), mode],
                                        cwd=self.dir, capture_output=True, text=True, timeout=180)
                peer.finish()
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(result.stdout.strip(), 'CONFIRMED')
                message = json.loads(peer.body)
                value = message['data']['v']
                if mode == 'large_escaped':
                    self.assertEqual(value, '\b' * ((maximum - 8) // 2))
                    self.assertGreater(len(peer.body), 59 * 1024 * 1024)
                else:
                    self.assertEqual(len(value.encode('utf-8')), maximum - 8)
                    self.assertGreater(len(peer.body), maximum)
                self.assertLess(len(peer.body), 64 * 1024 * 1024)

    def test_message_envelope_limit_before_any_connection(self):
        cp = __import__('os').pathsep.join([str(self.dir), str(ROOT / 'out')])
        result = subprocess.run(['java', '-Xmx512m', '-cp', cp, 'api.Runner', 'message_limit'],
                                cwd=self.dir, capture_output=True, text=True, timeout=15)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertEqual(result.stdout.strip(), 'LIMIT_OK')


if __name__ == '__main__':
    unittest.main()
