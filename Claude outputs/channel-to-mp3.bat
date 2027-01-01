@echo off
setlocal
where yt-dlp >nul 2>nul && where ffmpeg >nul 2>nul && where deno >nul 2>nul && goto ready

echo Installing the tools needed (one time only)...
winget install --id yt-dlp.yt-dlp -e
winget install --id Gyan.FFmpeg -e
winget install --id DenoLand.Deno -e
echo.
echo Done. Close this window and open the file again.
pause
exit /b

:ready
set "URL="
set /p "URL=Paste the channel link: "
if not defined URL exit /b
if not exist "%~dp0mp3" mkdir "%~dp0mp3"

yt-dlp -x --audio-format mp3 --audio-quality 0 --embed-metadata --embed-thumbnail ^
  --ignore-errors --windows-filenames --download-archive "%~dp0mp3\done.txt" ^
  -o "%~dp0mp3\%%(title)s.%%(ext)s" "%URL%"

echo.
echo Finished. Your files are in the mp3 folder.
pause
