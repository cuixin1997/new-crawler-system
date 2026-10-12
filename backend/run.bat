@echo off
chcp 65001 >nul
cd /d %~dp0

echo ============================================
echo   pi 风格接口服务 - 编译并启动
echo ============================================
echo.

if not exist out mkdir out

javac -encoding UTF-8 -d out App.java framework\*.java api\*.java
if errorlevel 1 (
    echo.
    echo [错误] 编译失败，请检查上方错误信息。
    pause
    exit /b 1
)

echo [成功] 编译完成，启动服务...
echo.
java -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -cp out App
pause
