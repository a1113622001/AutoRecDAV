@echo off
chcp 65001 >nul
setlocal

set "SCRIPT_DIR=%~dp0"
set "APK_RELEASE=%SCRIPT_DIR%AutoRecDAV-release.apk"
set "APK_DEBUG=%SCRIPT_DIR%app\build\outputs\apk\debug\app-debug.apk"
set "APK_TARGET="

if exist "%APK_RELEASE%" (
    set "APK_TARGET=%APK_RELEASE%"
) else if exist "%SCRIPT_DIR%app\build\outputs\apk\release\app-release.apk" (
    set "APK_TARGET=%SCRIPT_DIR%app\build\outputs\apk\release\app-release.apk"
) else if exist "%APK_DEBUG%" (
    set "APK_TARGET=%APK_DEBUG%"
)

if "%APK_TARGET%"=="" (
    echo [错误] 未找到 APK 文件，请先构建或确认 AutoRecDAV-release.apk 在本目录下。
    pause
    exit /b 1
)

where adb >nul 2>&1
if errorlevel 1 (
    if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" (
        set "PATH=%LOCALAPPDATA%\Android\Sdk\platform-tools;%PATH%"
    ) else (
        echo [错误] 未检测到 adb 命令，请安装 Android Platform Tools 或直接将 APK 传到手机点击安装。
        pause
        exit /b 1
    )
)

echo ========================================
echo   AutoRecDAV 一键安装工具
echo   APK: %APK_TARGET%
echo ========================================
echo.
echo [1/2] 正在检测已连接的 Android 设备...
adb devices
echo.
echo [2/2] 正在安装 / 覆盖升级 AutoRecDAV...
adb install -r "%APK_TARGET%"
if errorlevel 1 (
    echo.
    echo [失败] 安装未完成，请确认：
    echo   1. 手机已开启「开发者选项」和「USB 调试」并允许授权
    echo   2. 部分机型（小米/OPPO等）需同时开启「USB 安装」
    pause
    exit /b 1
)

echo.
echo [成功] AutoRecDAV 已安装到手机！
echo 请打开 App 完成：1) 麦克风/通知授权  2) 忽略电池优化  3) WebDAV 闭环测试
pause
