@echo off
setlocal
set VCBIN="C:\Program Files (x86)\Microsoft Visual Studio\2019\BuildTools\VC\Auxiliary\Build"

echo === x64 ===
call %VCBIN%\vcvars64.bat >nul
if errorlevel 1 exit /b 1
cl /nologo /LD /EHsc /O2 /W3 /DUNICODE /D_UNICODE phonecam_vc.cpp /Fex64\PhoneCamVC.dll /Fox64\ ^
   /link /DEF:phonecam_vc.def ole32.lib oleaut32.lib uuid.lib strmiids.lib user32.lib advapi32.lib winmm.lib
if errorlevel 1 exit /b 1

echo === x86 ===
call %VCBIN%\vcvarsamd64_x86.bat >nul
if errorlevel 1 exit /b 1
cl /nologo /LD /EHsc /O2 /W3 /DUNICODE /D_UNICODE phonecam_vc.cpp /Fex86\PhoneCamVC.dll /Fox86\ ^
   /link /DEF:phonecam_vc.def ole32.lib oleaut32.lib uuid.lib strmiids.lib user32.lib advapi32.lib winmm.lib
if errorlevel 1 exit /b 1

echo BUILD OK
