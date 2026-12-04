@echo off
REM Start Kestrel on Windows. Creates a virtualenv on first run.
setlocal
cd /d "%~dp0"

where aria2c >nul 2>nul
if errorlevel 1 (
  echo warning: aria2c not found - direct and torrent downloads will be disabled.
  echo   winget install aria2.aria2
  echo   winget install Gyan.FFmpeg
)

if not exist .venv (
  echo First run: creating a virtualenv and installing dependencies...
  python -m venv .venv
  .venv\Scripts\python -m pip install --quiet --upgrade pip
  .venv\Scripts\pip install --quiet -e .
)

.venv\Scripts\python -m kestrel %*
