"""Execute extracted production admission methods with real quota/cache code and local seams.

No Android runtime, device, server, production DB or network is accessed. The
counter records attempted CloudClient calls and real RequestLimiter SQLite reads.
"""
from pathlib import Path
import os
import re
import subprocess
import tempfile


def main():
    tests = Path(__file__).resolve().parent
    client = tests.parents[1]
    source = tests.parent / 'src/main/java/com/crawler/executor'
    kotlin = re.search(r'^kotlin\s*=\s*"([^"]+)"', (client/'gradle/libs.versions.toml').read_text(), re.M).group(1)
    cache = Path(os.environ.get('GRADLE_USER_HOME', Path.home()/'.gradle'))/'caches/modules-2/files-2.1'
    def jar(group, artifact, version):
        return str(next((cache/group/artifact/version).glob(f'*/{artifact}-{version}.jar')))
    std = jar('org.jetbrains.kotlin', 'kotlin-stdlib', kotlin)
    ann = jar('org.jetbrains', 'annotations', '13.0')
    compiler = [jar('org.jetbrains.kotlin', 'kotlin-compiler-embeddable', kotlin), std,
                jar('org.jetbrains.kotlin', 'kotlin-script-runtime', kotlin), jar('org.jetbrains.kotlin', 'kotlin-reflect', '1.6.10'),
                jar('org.jetbrains.kotlin', 'kotlin-daemon-embeddable', kotlin), jar('org.jetbrains.intellij.deps', 'trove4j', '1.0.20200330'),
                jar('org.jetbrains.kotlinx', 'kotlinx-coroutines-core-jvm', '1.6.4'), ann]
    json_jar = str(sorted((cache/'org.json/json').glob('*/*/json-*.jar'))[-1])
    text = (source/'TaskLoopService.kt').read_text(encoding='utf-8')
    methods = text[text.index('    private fun resetAdmission()'):text.index('    // ---------------- 单任务执行')]
    fields = text[text.index('    private val gateLogKeys'):text.index('    companion object {')]
    assert 'private fun pullCandidate(' in methods and 'hintedTargetApp: String?' in methods
    assert 'RequestLimiter.gateTask' in methods and 'RequestLimiter.bindingGeneration()' in methods
    fields = fields.replace('private val cooldowns = TaskCooldownGate()', 'private val cooldowns = injectedCooldowns')
    # Match the actual service wiring: only a current validated discovery hint
    # may skip metadata; old or invalid hints retain authoritative runtime reads.
    assert 'hints.targetsByTask[it]' in text
    cloud = (source/'CloudClient.kt').read_text(encoding='utf-8')
    guard = cloud[cloud.index('class TaskCallGuard('):cloud.index('class CloudApiException(')]
    with tempfile.TemporaryDirectory(prefix='task-cooldown-integration-') as temporary:
        work = Path(temporary)
        wrapper = '''package com.crawler.executor
import android.content.Context
import org.json.JSONObject
import org.json.JSONArray
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.ConcurrentHashMap
internal class AdmissionHarness(private val injectedCooldowns:TaskCooldownGate):Context() {
    private val loopFlag=AtomicBoolean(true)
    private var diagnosticTarget=""
    val ran=mutableListOf<Long>()
'''+fields+'''
    fun attempt(client:CloudClient,id:Long,scripts:TaskScriptPreflight,hint:String?=null)=
        pullCandidate(client,"fixture-device",id,scripts,hint)
    fun page(sync:JSONObject,client:CloudClient,scripts:TaskScriptPreflight):TaskCandidates.Result {
        val hints=TaskDiscoveryHints.parse(sync)
        val ids=sync.getJSONArray("taskIds")
        return TaskCandidates.run(ids.length(),{ids.getLong(it)},{loopFlag.get()&&!PyRunner.isBusy()},
            {pullCandidate(client,"fixture-device",it,scripts,hints.targetsByTask[it])}){_,e->throw e}
    }
    fun probeNow(app:String){cooldownProbeAt[app]=0L}
    fun knownTargets(sync:JSONObject){allBoundTargets=TaskDiscoveryHints.parse(sync).allBoundTargets;lastDiscoveryNanos=System.nanoTime()}
    fun discoveryOverdue(){lastDiscoveryNanos=System.nanoTime()-16_000_000_000L}
    fun waitForTargets()=waitForCoolingTargets()
    fun stop(){loopFlag.set(false)}
    fun running(value:Boolean){loopFlag.set(value)}
    fun reset()=resetAdmission()
    private fun JSONArray.toSet():Set<String> = (0 until length()).map{getString(it)}.toSet()
    private fun runTask(client:CloudClient,device:String,task:JSONObject,target:String,binding:String,meta:JSONObject){ran.add(task.getLong("taskId"))}
'''+methods+'\n}\n'
        (work/'AdmissionHarness.kt').write_text(wrapper, encoding='utf-8')
        (work/'TaskCallGuard.kt').write_text('package com.crawler.executor\nimport java.util.concurrent.CancellationException\n'+guard,encoding='utf-8')
        (work/'DateFormat.kt').write_text('package android.text.format\nobject DateFormat { fun format(pattern:String,time:Long):CharSequence = java.text.SimpleDateFormat(pattern).format(java.util.Date(time)) }\n',encoding='utf-8')
        for original in (tests/'request_limiter_stubs').glob('*.kt'):
            stub = original.read_text(encoding='utf-8')
            if original.name == 'AndroidStore.kt':
                stub = stub.replace('    fun rawQuery(sql:String,args:Array<out String>?):Cursor {',
                    '    fun rawQuery(sql:String,args:Array<out String>?):Cursor {\n        QueryProbe.reads++;QueryProbe.onRead?.invoke(sql,args)')
            (work/original.name).write_text(stub,encoding='utf-8')
        (work/'QueryProbe.kt').write_text('''package android.database.sqlite
object QueryProbe {var reads=0;var onRead:((String,Array<out String>?)->Unit)?=null}
''',encoding='utf-8')
        output = str(work/'classes')
        subprocess.run(['javac','-encoding','UTF-8','-d',output,str(source/'RequestLimitMath.java')],check=True,timeout=30)
        cp = os.pathsep.join([output,std,ann,json_jar])
        sources = [source/name for name in ('RequestLimiter.kt','TaskCooldownGate.kt','TaskDiscoveryHints.kt',
                    'TaskScriptPreflight.kt','TaskCandidates.kt','DeviceOperationArbiter.kt')]
        subprocess.run(['java','-cp',os.pathsep.join(compiler),'org.jetbrains.kotlin.cli.jvm.K2JVMCompiler',
            '-no-stdlib','-no-reflect','-nowarn','-jvm-target','17','-classpath',cp,'-d',output,
            *map(str,sources),str(tests/'TaskCooldownIntegrationRegression.kt'),*map(str,work.glob('*.kt'))],check=True,timeout=60)
        subprocess.run(['java','-Dfile.encoding=UTF-8','-cp',cp,'com.crawler.executor.TaskCooldownIntegrationRegression'],check=True,timeout=25)


if __name__ == '__main__':
    main()
