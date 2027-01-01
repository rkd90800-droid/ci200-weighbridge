@echo off
chcp 65001 >nul
title CI-200 계근 프로그램 EXE 빌드
cd /d "%~dp0"

if not exist ".venv\Scripts\python.exe" (
    echo [1/4] 가상환경 .venv 를 만듭니다...
    py -3 -m venv .venv 2>nul || python -m venv .venv
)
echo [2/4] 실행에 필요한 패키지를 설치합니다...
".venv\Scripts\python.exe" -m pip install -r requirements.txt
echo [3/4] PyInstaller 를 설치합니다...
".venv\Scripts\python.exe" -m pip install pyinstaller
echo [4/4] 단일 EXE 를 빌드합니다... ^(1~3분 걸립니다^)
".venv\Scripts\python.exe" -m PyInstaller --noconfirm --clean --onefile --windowed ^
    --name CI200_Weighbridge ^
    --hidden-import serial.tools.list_ports ^
    --hidden-import serial.tools.list_ports_windows ^
    --collect-submodules openpyxl ^
    main.py
if errorlevel 1 (
    echo.
    echo 빌드에 실패했습니다. 위 메시지를 확인하세요.
    pause
    exit /b 1
)
echo.
echo ============================================================
echo  빌드 완료: dist\CI200_Weighbridge.exe
echo  이 EXE 파일 하나만 다른 PC에 복사해 실행하면 됩니다.
echo  ^(같은 폴더에 weighbridge.db 파일이 자동으로 생깁니다^)
echo ============================================================
pause
