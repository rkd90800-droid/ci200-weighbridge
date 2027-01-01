# -*- coding: utf-8 -*-
"""CAS CI-200 차량 계근(계근대) 프로그램 — 실행 진입점.

실행:
    python main.py                  # 일반 실행 (weighbridge.db 사용)
    python main.py --sim            # 시작하자마자 시뮬레이터 켜기
    python main.py --db my.db       # 다른 DB 파일 사용
"""

from __future__ import annotations

import argparse
import sys
from pathlib import Path

# 소스로 실행할 때: 이 파일이 있는 폴더, PyInstaller EXE 로 실행할 때: EXE 가 있는 폴더
if getattr(sys, "frozen", False):
    BASE_DIR = Path(sys.executable).resolve().parent
else:
    BASE_DIR = Path(__file__).resolve().parent

if str(BASE_DIR) not in sys.path:
    sys.path.insert(0, str(BASE_DIR))


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(description="CAS CI-200 차량 계근 프로그램")
    parser.add_argument(
        "--db", default=str(BASE_DIR / "weighbridge.db"),
        help="SQLite 데이터베이스 파일 경로 (기본: 프로그램 폴더/weighbridge.db)",
    )
    parser.add_argument(
        "--sim", action="store_true",
        help="시작하자마자 시뮬레이터를 켠다 (저울 없이 시험용)",
    )
    args, qt_args = parser.parse_known_args(argv)

    try:
        from PySide6.QtCore import Qt
        from PySide6.QtWidgets import QApplication, QMessageBox
    except ImportError as exc:  # pragma: no cover
        print("PySide6 가 설치되어 있지 않습니다. run.bat 을 실행하거나")
        print("  pip install -r requirements.txt")
        print("를 먼저 실행하세요.", file=sys.stderr)
        print(f"({exc})", file=sys.stderr)
        return 1

    from database import Database

    app = QApplication([sys.argv[0]] + qt_args)
    app.setApplicationName("CI-200 차량 계근 프로그램")
    app.setOrganizationName("전자저울 전북총판")

    try:
        db = Database(args.db)
    except Exception as exc:
        QMessageBox.critical(
            None, "데이터베이스 오류",
            f"데이터베이스 파일을 열지 못했습니다.\n\n{args.db}\n\n{exc}",
        )
        return 1

    from ui.main_window import MainWindow

    window = MainWindow(db)
    window.show()

    if args.sim:
        window.comm.sim_btn.setChecked(True)

    return app.exec()


if __name__ == "__main__":
    sys.exit(main())
