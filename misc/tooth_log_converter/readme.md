# SD Tooth Log Converter

TODO: how exactly do we want to make this more user friendly? Should we write .csv right on the SD card? Should we use
rusEFI console to convert? A web based conversion/viewer? Else?

This program converts SD stored tooth logs to csv for analysis or replay as part of a unit test.

Create a log by setting "SD logger mode" to "trigger", then restart the ECU with an SD card present (but without USB connected), then crank/run/etc the engine to save a log. Restart again with USB to pull the log off.

# Usage

`./build.sh`

`./log_convert myToothLog.teeth convertedCsv.csv`

# Saleae Logic 2 (.sal)

`teeth2sal.py` turns a CSV `.teeth` log (`sdTriggerLogCsv` enabled) into a Logic 2 capture you can open with File -> Open.
Python 3, standard library only.

`python teeth2sal.py re_261026_181324.teeth` writes `re_261026_181324.sal` next to the input; several inputs or a
wildcard work too.

## GUI / standalone executable

`teeth2sal_gui.py` is a windowed front end (tkinter): add files or whole folders (subfolders included), choose
"next to each .teeth file" or one output folder, tick the options, Convert; then "Open last in Logic 2" or
"Open output folder". Files or folders dropped onto the executable (or passed on its command line) are converted
right away with the default options.

`./build_exe.sh` (Git Bash on Windows) installs PyInstaller into `build/venv` and writes a single-file
`dist/teeth2sal.exe` that needs no Python on the target PC. PyInstaller builds for the OS it runs on. The exe is
unsigned, so Windows SmartScreen may warn the first time it runs on another PC.

- Channels: Primary, Cam 1-4, Sync, TDC, one channel per Coils/Injectors bit, ACR. Channels that never go high are
  left out unless `--all` is given (16 channels max).
- Time: Logic t=0 is the first logged event by default (the ECU time of that event is in the capture notes);
  `--ecu-time` keeps the `Time[s]` column on the Logic time axis.
- Analog columns (VBatt, ET, InstantMAP, TPS) are not converted.
- Binary `.teeth` files cannot be converted: their timestamps are offsets from a per-buffer start time that is not
  written to the file.
- Saleae does not document `.sal` and may change it; the writer matches what Logic 2.4.48 saves.
