@echo off
rem 示例执行器启动脚本：连 ws://localhost:8081 注册为 sample-device（账号 worker1）
cd /d %~dp0
if not exist out\SampleWorker.class javac -encoding UTF-8 -cp out -d out examples\SampleWorker.java
java -Dfile.encoding=UTF-8 -cp out SampleWorker worker1 worker123 sample-device
pause
