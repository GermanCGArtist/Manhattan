@echo off
rem Installs Manhattan (mod id manhattan) into the "Bestes_projekt_1.26.3" Modrinth profile.
rem The version comes from gradle.properties; build first with build.bat.
rem Older Manhattan jars (also the ones from when it was called baritonequeue) and the old SurvivalKit, BuildTools and LoadChest addon jars are moved out of the mods
rem folder into mods-disabled (not deleted). Run only while Minecraft is closed.
setlocal
set "MODS=C:\Users\PC-Julian\AppData\Roaming\ModrinthApp\profiles\Bestes_projekt_1.26.3\mods"
set "OFF=C:\Users\PC-Julian\AppData\Roaming\ModrinthApp\profiles\Bestes_projekt_1.26.3\mods-disabled"
for /f "tokens=2 delims==" %%V in ('findstr /B "mod_version=" "%~dp0gradle.properties"') do set "VER=%%V"
set "JAR=%~dp0build\libs\manhattan-%VER%.jar"

powershell -NoProfile -Command "if (Get-CimInstance Win32_Process -Filter \"Name='javaw.exe'\" | Where-Object { $_.CommandLine -like '*Bestes_projekt_1.26.3*' }) { exit 1 } else { exit 0 }"
if errorlevel 1 (
  echo Minecraft is running with the Bestes_projekt_1.26.3 profile. Close it first, then run this again.
  exit /b 1
)
if not exist "%JAR%" (
  echo %JAR% is missing. Build it first: build.bat
  exit /b 1
)
if not exist "%OFF%" mkdir "%OFF%"
for %%F in ("%MODS%\baritone-*.jar" "%MODS%\baritoneui-*.jar" "%MODS%\survivalkit-*.jar" "%MODS%\buildtools-*.jar" "%MODS%\loadchest-*.jar" "%MODS%\baritonequeue-*.jar" "%MODS%\manhattan-*.jar") do (
  if exist "%%~F" (
    move /Y "%%~F" "%OFF%\" >nul && echo moved out: %%~nxF
  )
)
copy /Y "%JAR%" "%MODS%\" >nul && echo installed: manhattan-%VER%.jar
echo.
echo Now in the mods folder:
dir /B "%MODS%" | findstr /I "baritone survivalkit buildtools loadchest"
endlocal
