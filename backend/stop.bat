@echo off
chcp 65001 >nul
set PORT=8080

echo ============================================
echo   停止占用端口 %PORT% 的接口服务
echo ============================================

set FOUND=0
for /f "tokens=5" %%a in ('netstat -ano ^| findstr ":%PORT%" ^| findstr "LISTENING"') do (
    echo 正在结束进程 PID %%a ...
    taskkill /F /PID %%a >nul 2>&1
    set FOUND=1
)

if "%FOUND%"=="0" (
    echo 未发现占用端口 %PORT% 的进程，服务可能没有在运行。
) else (
    echo 已停止。
)
pause
