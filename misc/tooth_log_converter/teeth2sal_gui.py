#!/usr/bin/env python3
"""
Windowed front end for teeth2sal.py: pick rusEFI CSV .teeth trigger logs and convert them to Saleae Logic 2 .sal.

    python teeth2sal_gui.py [files or folders...]

Files and folders given on the command line - including ones dropped onto the built teeth2sal.exe - are added
and converted right away with the default options. build_exe.sh builds the standalone executable.
"""

import os
import queue
import subprocess
import sys
import threading
import tkinter as tk
from tkinter import filedialog, messagebox, ttk
from tkinter.scrolledtext import ScrolledText

import teeth2sal

APP_TITLE = "rusEFI .teeth to Logic 2 .sal"


def find_teeth(folder):
    found = []
    for root, _, names in os.walk(folder):
        for name in sorted(names):
            if name.lower().endswith(".teeth"):
                found.append(os.path.join(root, name))
    return found


def open_path(path):
    if sys.platform == "win32":
        os.startfile(path)
    elif sys.platform == "darwin":
        subprocess.Popen(["open", path])
    else:
        subprocess.Popen(["xdg-open", path])


class App:
    def __init__(self, root):
        self.root = root
        self.files = []
        self.events = queue.Queue()
        self.worker = None
        self.last_output = None
        self.last_folder = None

        root.title(APP_TITLE)
        root.minsize(640, 520)
        root.columnconfigure(0, weight=1)
        root.rowconfigure(4, weight=1)

        # input list
        inputs = ttk.LabelFrame(root, text="Trigger logs (.teeth, CSV format)", padding=8)
        inputs.grid(row=0, column=0, sticky="nsew", padx=10, pady=(10, 4))
        inputs.columnconfigure(0, weight=1)
        self.listbox = tk.Listbox(inputs, height=8, selectmode=tk.EXTENDED, activestyle="none")
        self.listbox.grid(row=0, column=0, rowspan=5, sticky="nsew")
        scroll = ttk.Scrollbar(inputs, orient=tk.VERTICAL, command=self.listbox.yview)
        scroll.grid(row=0, column=1, rowspan=5, sticky="ns")
        self.listbox.configure(yscrollcommand=scroll.set)
        ttk.Button(inputs, text="Add files...", command=self.add_files).grid(row=0, column=2, sticky="ew", padx=(8, 0))
        ttk.Button(inputs, text="Add folder...", command=self.add_folder).grid(row=1, column=2, sticky="ew",
                                                                              padx=(8, 0), pady=(4, 0))
        ttk.Button(inputs, text="Remove", command=self.remove_selected).grid(row=2, column=2, sticky="ew",
                                                                            padx=(8, 0), pady=(4, 0))
        ttk.Button(inputs, text="Clear", command=self.clear).grid(row=3, column=2, sticky="ew", padx=(8, 0),
                                                                 pady=(4, 0))
        self.listbox.bind("<Delete>", lambda e: self.remove_selected())

        # output location
        output = ttk.LabelFrame(root, text="Output", padding=8)
        output.grid(row=1, column=0, sticky="ew", padx=10, pady=4)
        output.columnconfigure(1, weight=1)
        self.out_mode = tk.StringVar(value="beside")
        self.out_dir = tk.StringVar()
        ttk.Radiobutton(output, text="Next to each .teeth file", variable=self.out_mode, value="beside",
                        command=self.update_out_state).grid(row=0, column=0, columnspan=3, sticky="w")
        ttk.Radiobutton(output, text="This folder:", variable=self.out_mode, value="folder",
                        command=self.update_out_state).grid(row=1, column=0, sticky="w", pady=(4, 0))
        self.out_entry = ttk.Entry(output, textvariable=self.out_dir)
        self.out_entry.grid(row=1, column=1, sticky="ew", padx=(4, 4), pady=(4, 0))
        self.out_browse = ttk.Button(output, text="Browse...", command=self.browse_out)
        self.out_browse.grid(row=1, column=2, pady=(4, 0))
        self.update_out_state()

        # options
        options = ttk.LabelFrame(root, text="Options", padding=8)
        options.grid(row=2, column=0, sticky="ew", padx=10, pady=4)
        self.ecu_time = tk.BooleanVar(value=False)
        self.include_all = tk.BooleanVar(value=False)
        ttk.Checkbutton(options, text="Logic time axis = ECU time (Time[s] column); default starts at the first event",
                        variable=self.ecu_time).grid(row=0, column=0, sticky="w")
        ttk.Checkbutton(options, text="Include channels that never go high (16 channels max)",
                        variable=self.include_all).grid(row=1, column=0, sticky="w", pady=(4, 0))

        # actions
        actions = ttk.Frame(root)
        actions.grid(row=3, column=0, sticky="ew", padx=10, pady=4)
        actions.columnconfigure(1, weight=1)
        self.convert_button = ttk.Button(actions, text="Convert", command=self.start_convert)
        self.convert_button.grid(row=0, column=0)
        self.progress = ttk.Progressbar(actions, mode="determinate")
        self.progress.grid(row=0, column=1, sticky="ew", padx=8)
        self.open_button = ttk.Button(actions, text="Open last in Logic 2", command=self.open_last,
                                      state=tk.DISABLED)
        self.open_button.grid(row=0, column=2)
        self.folder_button = ttk.Button(actions, text="Open output folder", command=self.open_folder,
                                        state=tk.DISABLED)
        self.folder_button.grid(row=0, column=3, padx=(4, 0))

        # log
        self.log_text = ScrolledText(root, height=10, wrap=tk.WORD, state=tk.DISABLED, font="TkDefaultFont")
        self.log_text.grid(row=4, column=0, sticky="nsew", padx=10, pady=(4, 10))

        self.log("Add CSV .teeth logs (sdTriggerLogCsv) and press Convert. Binary .teeth files cannot be converted.")
        root.after(50, self.poll)

    def log(self, message):
        self.log_text.configure(state=tk.NORMAL)
        self.log_text.insert(tk.END, message + "\n")
        self.log_text.see(tk.END)
        self.log_text.configure(state=tk.DISABLED)

    def add_paths(self, paths):
        added = 0
        for path in paths:
            candidates = find_teeth(path) if os.path.isdir(path) else [path]
            for f in candidates:
                f = os.path.abspath(f)
                if f not in self.files:
                    self.files.append(f)
                    # file name first so a long folder path cannot hide it
                    self.listbox.insert(tk.END, "%s    (%s)" % (os.path.basename(f), os.path.dirname(f)))
                    added += 1
        return added

    def add_files(self):
        paths = filedialog.askopenfilenames(title="Select .teeth logs",
                                            filetypes=[("rusEFI trigger logs", "*.teeth"), ("All files", "*.*")])
        self.add_paths(paths)

    def add_folder(self):
        folder = filedialog.askdirectory(title="Add every .teeth log in a folder (including subfolders)")
        if folder and not self.add_paths([folder]):
            self.log("No new .teeth files in %s" % folder)

    def remove_selected(self):
        for index in reversed(self.listbox.curselection()):
            self.listbox.delete(index)
            del self.files[index]

    def clear(self):
        self.listbox.delete(0, tk.END)
        self.files.clear()

    def update_out_state(self):
        state = tk.NORMAL if self.out_mode.get() == "folder" else tk.DISABLED
        self.out_entry.configure(state=state)
        self.out_browse.configure(state=state)

    def browse_out(self):
        folder = filedialog.askdirectory(title="Output folder for .sal files")
        if folder:
            self.out_dir.set(folder)

    def start_convert(self):
        if self.worker is not None:
            return
        if not self.files:
            messagebox.showinfo(APP_TITLE, "Add one or more .teeth files first.")
            return
        out_dir = None
        if self.out_mode.get() == "folder":
            out_dir = self.out_dir.get().strip()
            if not out_dir:
                messagebox.showinfo(APP_TITLE, "Choose an output folder.")
                return
            try:
                os.makedirs(out_dir, exist_ok=True)
            except OSError as e:
                messagebox.showerror(APP_TITLE, "Cannot create %s:\n%s" % (out_dir, e))
                return
        jobs = list(self.files)
        self.convert_button.configure(state=tk.DISABLED)
        self.progress.configure(maximum=len(jobs), value=0)
        self.worker = threading.Thread(target=self.run_jobs,
                                       args=(jobs, out_dir, self.ecu_time.get(), self.include_all.get()),
                                       daemon=True)
        self.worker.start()

    def run_jobs(self, jobs, out_dir, ecu_time, include_all):
        """Worker thread: talks to the window only through self.events."""
        ok = 0
        written = set()
        last = None
        for i, src in enumerate(jobs):
            base = os.path.splitext(os.path.basename(src))[0]
            folder = out_dir or os.path.dirname(src)
            dst = os.path.join(folder, base + ".sal")
            # same file name from two input folders: do not overwrite the first result
            n = 2
            while os.path.normcase(dst) in written:
                dst = os.path.join(folder, "%s_%d.sal" % (base, n))
                n += 1
            names = (src, os.path.basename(src)), (dst, os.path.basename(dst))

            def log(message):
                # full paths are in the list and behind "Open output folder"
                for path, name in names:
                    message = message.replace(path, name)
                self.events.put(("log", message))

            try:
                teeth2sal.convert(src, dst, ecu_time, include_all, log=log)
                written.add(os.path.normcase(dst))
                last = dst
                ok += 1
            except Exception as e:
                log("%s: skipped: %s" % (src, e))
            self.events.put(("progress", i + 1))
        self.events.put(("done", ok, len(jobs) - ok, last))

    def poll(self):
        try:
            while True:
                event = self.events.get_nowait()
                if event[0] == "log":
                    self.log(event[1])
                elif event[0] == "progress":
                    self.progress.configure(value=event[1])
                elif event[0] == "done":
                    _, ok, failed, last = event
                    self.worker = None
                    self.convert_button.configure(state=tk.NORMAL)
                    self.log("Done: %d converted, %d skipped." % (ok, failed))
                    if last:
                        self.last_output = last
                        self.last_folder = os.path.dirname(last)
                        self.open_button.configure(state=tk.NORMAL)
                        self.folder_button.configure(state=tk.NORMAL)
        except queue.Empty:
            pass
        self.root.after(50, self.poll)

    def open_last(self):
        if self.last_output:
            try:
                open_path(self.last_output)
            except OSError as e:
                messagebox.showerror(APP_TITLE, "Cannot open %s:\n%s" % (self.last_output, e))

    def open_folder(self):
        if self.last_folder:
            open_path(self.last_folder)


def main():
    if sys.platform == "win32":
        try:
            import ctypes
            # crisp text on scaled displays
            ctypes.windll.shcore.SetProcessDpiAwareness(1)
        except (AttributeError, OSError):
            pass
    root = tk.Tk()
    app = App(root)
    if len(sys.argv) > 1 and app.add_paths(sys.argv[1:]):
        root.after(200, app.start_convert)
    root.mainloop()


if __name__ == "__main__":
    main()
