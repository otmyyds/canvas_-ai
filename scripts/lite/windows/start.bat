@echo off
chcp 65001 >nul
cd /d "%~dp0"
if not exist "%~dp0start.ps1" (
  echo ============================================================
  echo 请先完整解压压缩包！
  echo 请不要在压缩软件里直接双击运行：请右键压缩包选择“全部解压”到普通文件夹（例如 D:\DocCanvas-Lite），再双击 start.bat。
  echo ============================================================
  pause
  exit /b 1
)
if not exist "%~dp0runtime\jre\bin\java.exe" (
  echo ============================================================
  echo 程序文件不完整（缺少内置 Java 运行环境）。
  echo 请把压缩包“全部解压”到普通文件夹后再运行，不要只解压 start.bat。
  echo ============================================================
  pause
  exit /b 1
)
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0start.ps1" %*
if errorlevel 1 (
  pause
  exit /b 1
)
exit /b 0