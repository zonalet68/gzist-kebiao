@echo off
chcp 65001 >nul
echo ========================================
echo   强制扫码登录（忽略已保存的会话）
echo ========================================
echo.

:: 删除已保存的教务和CAS会话，强制重新扫码
if exist "%~dp0日志\jw_cookies.json" (
    del "%~dp0日志\jw_cookies.json"
    echo [✓] 已删除 jw_cookies.json
)
if exist "%~dp0日志\cas_session.json" (
    del "%~dp0日志\cas_session.json"
    echo [✓] 已删除 cas_session.json
)
echo.

:: 运行课表脚本（不传参数=当前周，传数字=指定周次）
echo 正在启动扫码登录...
python "%~dp0教务课表.py" %1

echo.
echo 按任意键退出...
pause >nul