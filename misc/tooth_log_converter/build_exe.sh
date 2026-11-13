#!/bin/bash

# Builds the teeth2sal GUI as a single-file executable with PyInstaller: dist/teeth2sal.exe on Windows,
# dist/teeth2sal elsewhere. PyInstaller only builds for the OS it runs on. PyInstaller is installed into
# build/venv so the system Python stays untouched. On Windows run from Git Bash.

set -e
cd "$(dirname "$0")"

if [ -n "$PYTHON" ]; then
	PY="$PYTHON"
elif [ "$OS" = "Windows_NT" ]; then
	# on Windows "python3" may be the Microsoft Store stub
	PY=python
else
	PY=python3
fi

if [ ! -d build/venv ]; then
	"$PY" -m venv build/venv
fi
if [ -x build/venv/Scripts/python.exe ]; then
	VENV_PY=build/venv/Scripts/python.exe
else
	VENV_PY=build/venv/bin/python
fi

"$VENV_PY" -m pip install --quiet --upgrade pyinstaller
"$VENV_PY" -m PyInstaller --noconfirm --clean --onefile --windowed --name teeth2sal \
	--distpath dist --workpath build/pyinstaller --specpath build teeth2sal_gui.py

ls -l dist
