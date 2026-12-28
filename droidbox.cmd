@echo off
setlocal
set "ROOT=%~dp0"
where py >nul 2>nul
if %errorlevel%==0 (
  py -3 "%ROOT%droidbox" %*
  exit /b %errorlevel%
)
where python >nul 2>nul
if %errorlevel%==0 (
  python "%ROOT%droidbox" %*
  exit /b %errorlevel%
)
where uv >nul 2>nul
if %errorlevel%==0 (
  uv run --python 3.11 python "%ROOT%droidbox" %*
  exit /b %errorlevel%
)
echo [DroidBox] Python 3.11+ or uv is required. Install uv: https://docs.astral.sh/uv/
exit /b 1
