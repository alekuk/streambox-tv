@rem Gradle wrapper launcher for StreamBoxTV (Windows).
@echo off
set DIRNAME=%~dp0
if "%DIRNAME%"=="" set DIRNAME=.
java -jar "%DIRNAME%gradle\wrapper\gradle-wrapper.jar" %*
