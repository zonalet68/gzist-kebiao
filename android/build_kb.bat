@echo off
chcp 65001 >nul
setlocal enabledelayedexpansion
cd /d "%~dp0"

rem Kebiao APK build (pure command line, mirrors build.bat 6 steps)

rem toolchain location: env override > sibling project > legacy path
set "TOOLS="
if defined KB_TOOLS set "TOOLS=%KB_TOOLS%"
if not defined TOOLS if exist "%~dp0..\..\查寝综合\tools\android.jar" set "TOOLS=%~dp0..\..\查寝综合\tools"
if not defined TOOLS if exist "C:\Users\A3095\Desktop\ALL\Create\查寝综合\tools\android.jar" set "TOOLS=C:\Users\A3095\Desktop\ALL\Create\查寝综合\tools"
if not defined TOOLS (
    echo [X] toolchain not found; set KB_TOOLS to directory containing android.jar
    exit /b 1
)
rem aapt2/apksigner 不接受含中文的路径：镜像一个纯 ASCII 的目录链接到 tools
rem TEMP 可能为纯 ASCII；若含非 ASCII 则用 C:\kb_tools 兜底
set "TOOLS_ASCII=%TEMP%\kb_tools"
for /f "delims=" %%i in ('powershell -NoProfile -Command "if ('%TEMP%' -match '[^\x00-\x7F]') { 'NONASCII' } else { 'ASCII' }"') do set "TEMP_KIND=%%i"
if "%TEMP_KIND%"=="NONASCII" set "TOOLS_ASCII=C:\kb_tools"
if not exist "%TOOLS_ASCII%\android.jar" (
    if exist "%TOOLS_ASCII%" rd /s /q "%TOOLS_ASCII%" >nul 2>&1
    mklink /J "%TOOLS_ASCII%" "%TOOLS%" >nul 2>&1
    if not exist "%TOOLS_ASCII%\android.jar" (
        xcopy "%TOOLS%" "%TOOLS_ASCII%" /E /I /Q /Y >nul
        if errorlevel 1 goto :fail
    )
)
if not exist "%TOOLS_ASCII%\android.jar" (
    echo [X] cannot stage toolchain to ASCII path: %TOOLS_ASCII%
    exit /b 1
)
set "TOOLS=%TOOLS_ASCII%"
set "BT=%TOOLS%\android-14"
set "JAR=%TOOLS%\android.jar"
set "LAMBDA=%BT%\core-lambda-stubs.jar"
set "SRCROOT=%~dp0kebiao"
set "BUILD_TAG=%RANDOM%%RANDOM%"
set "OUT=%TEMP%\kb_build_%BUILD_TAG%"
set "APK=%OUT%\kebiao-v1.apk"
set "KS=%~dp0debug.keystore"
set "TMP_SRC=%TEMP%\kb_src_%BUILD_TAG%"

echo ============================================
echo   Kebiao APK build
echo ============================================

if "%JAVA_HOME%"=="" (
    echo [X] JAVA_HOME not set
    exit /b 1
)
if not exist "%JAVA_HOME%\bin\javac.exe" (
    echo [X] javac not found under JAVA_HOME
    exit /b 1
)
if not exist "%JAR%" (
    echo [X] missing %JAR%
    exit /b 1
)
if not exist "%BT%\aapt2.exe" (
    echo [*] extracting build-tools...
    powershell -NoProfile -Command "Expand-Archive -Path '%TOOLS%\build-tools.zip' -DestinationPath '%TOOLS%' -Force"
    if errorlevel 1 goto :fail
    if not exist "%BT%\aapt2.exe" (
        echo [X] build-tools not ready
        exit /b 1
    )
)
if not exist "%SRCROOT%\app\src\main\AndroidManifest.xml" (
    echo [X] source not found: %SRCROOT%
    exit /b 1
)

rem copy to pure-ASCII temp path (aapt2 rejects non-ASCII paths)
if exist "%TMP_SRC%" rd /s /q "%TMP_SRC%"
mkdir "%TMP_SRC%" 2>nul
xcopy "%SRCROOT%\app" "%TMP_SRC%\app" /E /I /Q /Y >nul
if errorlevel 1 goto :fail
if not exist "%TMP_SRC%\app\src\main\AndroidManifest.xml" (
    echo [X] copy to temp dir failed
    exit /b 1
)
set "SRC=%TMP_SRC%\app\src\main"

if exist "%OUT%" rd /s /q "%OUT%"
mkdir "%OUT%\gen" 2>nul
mkdir "%OUT%\classes" 2>nul
mkdir "%OUT%\dex" 2>nul

echo [1/6] aapt2 compile resources...
"%BT%\aapt2.exe" compile --dir "%SRC%\res" -o "%OUT%\res.zip"
if errorlevel 1 goto :fail

echo [2/6] aapt2 link...
"%BT%\aapt2.exe" link -o "%OUT%\base.apk" -I "%JAR%" --manifest "%SRC%\AndroidManifest.xml" --java "%OUT%\gen" --min-sdk-version 24 --target-sdk-version 36 "%OUT%\res.zip"
if errorlevel 1 goto :fail

echo [3/6] javac...
powershell -NoProfile -Command "$f = Get-ChildItem -Recurse '%SRC%\java' -Filter *.java | ForEach-Object { $_.FullName }; $f += '%OUT%\gen\com\gzist\kebiao\R.java'; $f | ForEach-Object { '\"' + $_.Replace([char]92,'/') + '\"' } | Set-Content -Encoding ASCII '%OUT%\sources.txt'"
if errorlevel 1 goto :fail
if not exist "%OUT%\sources.txt" goto :fail
"%JAVA_HOME%\bin\javac.exe" -source 8 -target 8 -bootclasspath "%JAR%;%LAMBDA%" -encoding UTF-8 -d "%OUT%\classes" @"%OUT%\sources.txt"
if errorlevel 1 goto :fail

echo [4/6] r8 (shrink + obfuscate)...
"%JAVA_HOME%\bin\jar.exe" cf "%OUT%\classes.jar" -C "%OUT%\classes" .
if errorlevel 1 goto :fail
rem keep manifest-referenced class names; everything else gets obfuscated
(
echo -keep class com.gzist.kebiao.MainActivity { *; }
echo -keep class com.gzist.kebiao.ReminderReceiver { *; }
echo -keep class com.gzist.kebiao.MuteReceiver { *; }
echo -keep class com.gzist.kebiao.BootReceiver { *; }
echo -keep class com.gzist.kebiao.FluidCloudService { *; }
echo -keep class com.gzist.kebiao.ShareProvider { *; }
echo -keep class com.gzist.kebiao.KbWidgetProvider { *; }
echo -keep class com.gzist.kebiao.WidgetSmall { *; }
echo -keep class com.gzist.kebiao.WidgetLarge { *; }
echo -keep class com.gzist.kebiao.WidgetTickReceiver { *; }
echo -keepattributes Signature,InnerClasses,EnclosingMethod,Exceptions
echo -dontwarn **
) > "%OUT%\rules.pro"
"%JAVA_HOME%\bin\java.exe" -cp "%BT%\lib\d8.jar" com.android.tools.r8.R8 --release --lib "%JAR%" --min-api 24 --pg-conf "%OUT%\rules.pro" --output "%OUT%\dex" "%OUT%\classes.jar"
if errorlevel 1 goto :fail

echo [5/6] add dex into apk...
pushd "%OUT%\dex"
"%BT%\aapt.exe" add "%OUT%\base.apk" classes.dex
popd
if errorlevel 1 goto :fail

echo [6/6] zipalign + sign...
"%BT%\zipalign.exe" -p -f 4 "%OUT%\base.apk" "%OUT%\aligned.apk"
if errorlevel 1 goto :fail

rem keystore lives beside this script; work on an ASCII-path copy (apksigner.bat dislikes non-ASCII args)
rem NEVER silently generate a new key: that would break overwrite installs
if not exist "%~dp0debug.keystore" (
    echo [X] debug.keystore missing beside this script
    exit /b 1
)
set "KS=%OUT%\debug.keystore"
copy /y "%~dp0debug.keystore" "%KS%" >nul
if errorlevel 1 goto :fail
if not exist "%KS%" goto :fail

call "%BT%\apksigner.bat" sign --ks "%KS%" --ks-pass pass:android --key-pass pass:android --out "%APK%" "%OUT%\aligned.apk"
if errorlevel 1 goto :fail

call "%BT%\apksigner.bat" verify "%APK%"
if errorlevel 1 goto :fail

rem copy APK back beside this script
copy /y "%APK%" "%~dp0kebiao-v1.apk" >nul
if errorlevel 1 goto :fail
if not exist "%~dp0kebiao-v1.apk" goto :fail
for %%A in ("%~dp0kebiao-v1.apk") do if %%~zA LEQ 0 goto :fail

echo.
echo ============================================
echo   BUILD SUCCESS
echo   APK: %~dp0kebiao-v1.apk
echo ============================================
for %%A in ("%~dp0kebiao-v1.apk") do echo   size: %%~zA bytes
exit /b 0

:fail
echo.
echo [X] build failed
exit /b 1
