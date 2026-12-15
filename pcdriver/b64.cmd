@echo off
cd /d "%~dp0"
call "C:\Program Files (x86)\Microsoft Visual Studio\2019\BuildTools\VC\Auxiliary\Build\vcvars64.bat" >nul
cl /nologo /LD /EHsc /O2 /W3 /DUNICODE /D_UNICODE phonecam_vc.cpp /Fex64\PhoneCamVC.dll /Fox64\ /link /DEF:phonecam_vc.def ole32.lib oleaut32.lib uuid.lib strmiids.lib user32.lib advapi32.lib winmm.lib
