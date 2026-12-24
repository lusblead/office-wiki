@echo off
setlocal DisableDelayedExpansion
"%~dp0agent\python.exe" -B -X utf8 "%~dp0agent\wiki_cli.py" %*
exit /b %errorlevel%
