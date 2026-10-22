"""Official MCP SDK against a real, isolated JDK HTTP server on a random loopback port.

Uses mcp_protocol's allowlisted in-memory Db and fixture API; never starts App,
reads database configuration, writes business data, or connects to production.
The optional SDK is a test dependency only: pip install "mcp>=2.0,<3".
Run: python -B -X utf8 backend/tests/mcp_sdk_loopback.py
"""
from pathlib import Path
import asyncio
import concurrent.futures
import importlib.metadata
import json
import os
import shutil
import subprocess
import sys
import tempfile

from mcp_protocol import DB_FIXTURE, SOURCE


HTTP_SOURCE = r'''
package framework;
import com.sun.net.httpserver.HttpServer;
import java.io.*;
import java.net.*;
import java.lang.reflect.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

public final class McpHttpLoopback {
 @SuppressWarnings("unchecked") public static void main(String[] args)throws Exception {
  if(!"mcp-no-database-fixture".equals(Db.info().get("database")) || !Db.class.getProtectionDomain().getCodeSource().getLocation().getPath().contains("fixture"))throw new AssertionError("DB fixture isolation");
  Field usersField=AuthManager.class.getDeclaredField("users");usersField.setAccessible(true);
  var users=(List<AuthManager.User>)usersField.get(null);
  var user=new AuthManager.User();user.username="mcp-sdk-admin";user.group="admin";user.salt="isolated-sdk-fixture";user.hash="isolated-sdk-fixture";users.add(user);
  var api=new McpProtocolTest.FixtureServer();
  McpEndpoint.init(api);
  var credential=McpAccess.create(user.username,"");
  McpAccess.clearRequest();
  var http=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
  var executor=Executors.newFixedThreadPool(8);http.setExecutor(executor);
  http.createContext("/mcp",McpEndpoint::handle);
  http.start();
  System.out.println("LOOPBACK_READY "+Json.write(Map.of("url","http://127.0.0.1:"+http.getAddress().getPort()+"/mcp","secret",credential.get("secret"))));
  System.out.flush();
  try { new BufferedReader(new InputStreamReader(System.in,StandardCharsets.UTF_8)).readLine(); }
  finally {http.stop(0);executor.shutdownNow();McpAccess.clearRequest();}
  if(Db.unexpected!=0 || api.writes!=0)throw new AssertionError("SDK must only use fixture reads");
  System.out.println("LOOPBACK_STOPPED reads_only=true unexpected_sql=0");
 }
}
'''


async def exercise(url, secret):
    import httpx2
    from mcp import ClientSession
    from mcp import types
    from mcp.client.streamable_http import streamable_http_client

    results = []
    for era in ("modern", "legacy"):
        async with httpx2.AsyncClient(
            headers={"Authorization": "Bearer " + secret},
            timeout=10.0,
            follow_redirects=False,
            trust_env=False,
        ) as client:
            async with streamable_http_client(url, http_client=client) as (read, write):
                async with ClientSession(read, write, read_timeout_seconds=10) as session:
                    if era == "modern":
                        discovered = await session.discover()
                        assert "2026-07-28" in discovered.supported_versions
                        assert session.protocol_version == "2026-07-28"
                    else:
                        initialized = await session.initialize()
                        assert initialized.protocol_version == "2025-11-25"
                    names, cursor = [], None
                    while True:
                        catalog = await session.list_tools(params=types.PaginatedRequestParams(cursor=cursor) if cursor else None)
                        names.extend(tool.name for tool in catalog.tools)
                        cursor = catalog.next_cursor
                        if not cursor:
                            break
                    assert "task_get" in names and "task_list" in names
                    assert len(names) == 54 and "script_commands_list" in names and "script_command_get" in names
                    assert "device_snapshot" in names and "device_ui_action" in names
                    assert "Database_query" not in names and "pi_login" not in names
                    task = await session.call_tool("task_get", {"id": 7})
                    assert not task.is_error
                    content = task.structured_content
                    assert content and content["data"]["id"] == 7
                    commands = await session.call_tool("script_commands_list", {"q": "SELF.UI.TAP", "pageSize": 7})
                    assert not commands.is_error
                    assert any(item["id"] == "ui.tap" for item in commands.structured_content["data"]["items"])
                    command = await session.call_tool("script_command_get", {"id": "self.ui.tap"})
                    assert not command.is_error
                    sdk_version = command.structured_content["data"]["catalogVersion"]
                    assert len(sdk_version) == 64 and command.structured_content["data"]["command"]["parameters"]
                    positional = await session.call_tool("script_command_get", {"id": "ui.click_text"})
                    assert all(p["kind"] == "positional_only" for p in positional.structured_content["data"]["command"]["parameters"])
                    app_open = await session.call_tool("script_command_get", {"id": "app.open"})
                    assert "hookReady" in app_open.structured_content["data"]["command"]["returnFields"]
                    snapshot = await session.call_tool("device_snapshot", {"deviceId": 1})
                    assert not snapshot.is_error
                    assert snapshot.structured_content["data"]["status"] == "succeeded"
                    assert any(getattr(item, "type", "") == "image" and item.mime_type == "image/png" for item in snapshot.content)
                    resources = await session.list_resources()
                    assert resources.resources
                    resource = await session.read_resource(resources.resources[0].uri)
                    assert resource.contents
                    assert {"crawler://sdk/commands", "crawler://skills/crawler-script"} <= {str(item.uri) for item in resources.resources}
                    sdk_resource = await session.read_resource("crawler://sdk/commands")
                    sdk_document = json.loads(sdk_resource.contents[0].text)
                    assert sdk_document["catalogVersion"] == sdk_version and len(sdk_document["commands"]) == 72
                    skill = await session.read_resource("crawler://skills/crawler-script")
                    assert "script_commands_list" in skill.contents[0].text
                    for name in ("authoring", "draft-workflow", "device-debug", "validation"):
                        uri = "crawler://skills/crawler-script/" + name
                        assert uri in {str(item.uri) for item in resources.resources}
                        reference = await session.read_resource(uri)
                        assert reference.contents[0].text.strip()
                    templates = await session.list_resource_templates()
                    assert templates.resource_templates == []
                    prompts = await session.list_prompts()
                    assert any(prompt.name == "diagnose_task" for prompt in prompts.prompts)
                    workflow = await session.get_prompt("diagnose_task", {"taskId": "7"})
                    assert workflow.messages
                    script_workflow = await session.get_prompt("write_crawler_script", {"goal": "编写测试采集草稿"})
                    assert "script_command_get" in script_workflow.messages[0].content.text
                    results.append({"era": era, "protocol": session.protocol_version, "tools": len(names), "commands": len(sdk_document["commands"]), "calls": "task_get/SDK list/get/resources/prompts"})
    return results


def main():
    # Importing here makes a missing optional SDK a clear test setup error.
    sdk_version = importlib.metadata.version("mcp")
    backend = Path(__file__).resolve().parents[1]
    with tempfile.TemporaryDirectory(prefix="mcp-sdk-loopback-isolated-") as directory:
        work = Path(directory)
        production, fixture = work / "production", work / "fixture"
        production.mkdir()
        (fixture / "framework").mkdir(parents=True)
        (fixture / "framework" / "Db.java").write_text(DB_FIXTURE, encoding="utf-8")
        (fixture / "framework" / "McpProtocolTest.java").write_text(SOURCE, encoding="utf-8")
        (fixture / "framework" / "McpHttpLoopback.java").write_text(HTTP_SOURCE, encoding="utf-8")
        sources = [backend / "App.java", *sorted((backend / "framework").glob("*.java")), *sorted((backend / "api").glob("*.java"))]
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-d", str(production), *map(str, sources)], cwd=work, check=True)
        subprocess.run([shutil.which("javac"), "-encoding", "UTF-8", "-cp", str(production), "-d", str(fixture), *map(str, fixture.rglob("*.java"))], cwd=work, check=True)
        process = subprocess.Popen(
            [shutil.which("java"), "-Xmx256m", "-Dfile.encoding=UTF-8", "-cp", os.pathsep.join((str(fixture), str(production))), "framework.McpHttpLoopback"],
            cwd=work, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
            text=True, encoding="utf-8",
        )
        startup = concurrent.futures.ThreadPoolExecutor(max_workers=1)
        def read_ready():
            while True:
                line = process.stdout.readline()
                if not line:
                    raise RuntimeError("Isolated SDK server exited before readiness")
                if line.startswith("LOOPBACK_READY "):
                    return json.loads(line[len("LOOPBACK_READY "):])
        try:
            ready = startup.submit(read_ready).result(timeout=15)
            results = asyncio.run(asyncio.wait_for(exercise(ready["url"], ready["secret"]), timeout=45))
        finally:
            if process.poll() is None:
                try:
                    output, errors = process.communicate("stop\n", timeout=10)
                except subprocess.TimeoutExpired:
                    process.kill()
                    output, errors = process.communicate(timeout=5)
            else:
                output, errors = process.communicate(timeout=15)
            startup.shutdown(wait=False, cancel_futures=True)
            if process.returncode:
                raise RuntimeError("Isolated SDK server failed; exit=" + str(process.returncode))
            if errors.strip():
                print(errors.strip(), file=sys.stderr)
            if "LOOPBACK_STOPPED reads_only=true unexpected_sql=0" not in output:
                raise AssertionError("Missing fixture shutdown/isolation confirmation")
        print(json.dumps({"result": "PASS", "sdk": "official Python MCP", "sdkVersion": sdk_version, "transport": "real JDK HttpServer / random 127.0.0.1 port", "checks": results, "productionAccess": False}, ensure_ascii=False))


if __name__ == "__main__":
    main()
