@echo off
chcp 65001 >nul
title CI-200 차량 계근 프로그램
cd /d "%~dp0"

if not exist ".venv\Scripts\python.exe" (
    echo [1/3] 처음 실행입니다. 가상환경 .venv 를 만듭니다...
    py -3 -m venv .venv 2>nul || python -m venv .venv
    if errorlevel 1 (
        echo.
        echo Python 3.10 이상이 설치되어 있어야 합니다.
        echo https://www.python.org/downloads/ 에서 설치하세요. ^(Add python.exe to PATH 체크^)
        pause
        exit /b 1
    )
    echo [2/3] 필요한 패키지 ^(PySide6, pyserial, openpyxl^)를 설치합니다...
    ".venv\Scripts\python.exe" -m pip install --upgrade pip
    ".venv\Scripts\python.exe" -m pip install -r requirements.txt
    if errorlevel 1 (
        echo 패키지 설치에 실패했습니다. 인터넷 연결을 확인하고 다시 실행하세요.
        pause
        exit /b 1
    )
)

echo [3/3] 프로그램을 실행합니다...
".venv\Scripts\python.exe" main.py %*
if errorlevel 1 (
    echo.
    echo 프로그램이 오류로 종료되었습니다. 위 메시지를 확인하세요.
    pause
)
