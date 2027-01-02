package com.rusefi.ui.widgets.tune;

import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.text.DecimalFormatSymbols;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * [tag:ve_session_report] What one session did, as the text of a spreadsheet file (CSV): a line per cell of every table
 * it could write. It only reads, and asks for no proposal: the VE is what the tables hold, so what the ECU was seen to
 * run, and all else is what the views show. It is taken again until nothing of the session is on its way any more
 * ({@link #settle}), and never changes after that.
 * <p>
 * Excel splits a line at the computer's own list separator and reads a number by its own decimal mark: "5.7" is a date
 * where the computer writes 5,7. So numbers have the computer's decimal mark, the separator is the one that goes with
 * it (a semicolon beside a decimal comma, else a comma), and the first line, "sep=;", tells Excel and the window in
 * which LibreOffice opens such a file which one it is, whatever is set on the computer.
 */
final class VeSessionReport {
    /** From Stop on, at most this long: as long as the ECU has to take the last write, and a little more. */
    static final double SETTLE_SECONDS = VeLiveWriter.CONFIRM_SECONDS + 2;
    static final String EXTENSION = ".csv";
    private static final String END = "\r\n";
    static final String LOCKED = "Locked";
    static final String BY_HAND = "edited by hand";
    static final String AT_LIMIT = "at the session limit at Stop";
    static final String AT_LEAST = "error is at least this much";
    static final String UNCONFIRMED = "last change not confirmed by the ECU";

    final VeLiveSession session;
    /** The connection at Stop; null for none. */
    @Nullable
    final Object connection;
    /** When it settles at the latest, on the clock of live tuning. */
    final double until;
    private final long stoppedAt;
    private final boolean decimalComma;
    private final char separator;
    private String csv = "";
    private boolean settled;

    /**
     * @param stoppedAt when Stop was pressed, in epoch milliseconds
     * @param now       the same on the clock of live tuning
     * @param region    the one the computer writes numbers for
     */
    VeSessionReport(VeLiveSession session, @Nullable Object connection, long stoppedAt, double now, Locale region) {
        this.session = session;
        this.connection = connection;
        this.stoppedAt = stoppedAt;
        until = now + SETTLE_SECONDS;
        decimalComma = DecimalFormatSymbols.getInstance(region).getDecimalSeparator() == ',';
        separator = decimalComma ? ';' : ',';
    }

    /** "ve-report_2026-12-31_17-51-00.csv", with the time of Stop. */
    String fileName() {
        return "ve-report_" + DateTimeFormatter.ofPattern("yyyy-MM-dd_HH-mm-ss", Locale.ROOT)
            .format(Instant.ofEpochMilli(stoppedAt).atZone(ZoneId.systemDefault())) + EXTENSION;
    }

    boolean settled() {
        return settled;
    }

    /** What was taken last stays. */
    void settle() {
        settled = true;
    }

    /** There is a text, and it does not change any more. */
    boolean ready() {
        return settled && !csv.isEmpty();
    }

    String text() {
        return csv;
    }

    /**
     * Takes everything anew, in one step, so that a cell's VE and its error belong together.
     * @param cells  as the tables show them now
     * @param result knows the cells that were at the session limit at Stop
     */
    void take(VeTableCells cells, VeSessionResult result) {
        StringBuilder text = new StringBuilder("sep=").append(separator).append(END);
        line(text, "Cylinder", loadHeader(), "RPM", "Start VE", "End VE", "Change %", "AFR error % (+ lean)",
            "Data seconds", "State", "Note");
        for (int t = 0; t < session.tunes.size(); t++) {
            if (!session.writable(t)) {
                continue;
            }
            VeAutotune tune = session.tunes.get(t);
            VeTableCells.Table shown = cells.tables[t];
            String cylinder = VeTableView.cylinderName(tune.ve.title);
            for (int row = 0; row < tune.ve.y.length; row++) {
                for (int col = 0; col < tune.ve.x.length; col++) {
                    double start = session.veAtStart(t, row, col);
                    double end = tune.ve.values[row][col];
                    VeCellNeed need = shown.need[row][col];
                    line(text, cylinder, number(VeLimits.number(tune.ve.y[row], tune.ve.yRatio)),
                        number(VeLimits.number(tune.ve.x[col])), number(start), number(end),
                        number(start > 0 ? (end / start - 1) * 100 : Double.NaN), number(shown.error[row][col]),
                        number(shown.seconds[row][col]),
                        need.why == VeCellNeed.Why.LOCKED ? LOCKED : need.look.label,
                        note(t, row, col, shown, result));
                }
            }
        }
        csv = text.toString();
    }

    private String note(int table, int row, int col, VeTableCells.Table shown, VeSessionResult result) {
        List<String> parts = new ArrayList<>();
        if (session.handEdited(table, row, col)) {
            parts.add(BY_HAND);
        }
        if (session.unconfirmed(table, row, col)) {
            parts.add(UNCONFIRMED);
        }
        if (result.atLimit(table, row, col)) {
            parts.add(AT_LIMIT);
        }
        if (shown.edge[row][col] != 0 && Double.isFinite(shown.error[row][col])) {
            // [tag:ve_range_edge]
            parts.add(AT_LEAST);
        }
        return String.join("; ", parts);
    }

    /** With the unit, where all the tables have the same one. */
    private String loadHeader() {
        String unit = null;
        for (int t = 0; t < session.tunes.size(); t++) {
            if (session.writable(t)) {
                String own = session.tunes.get(t).loadUnit;
                unit = unit == null || unit.equals(own) ? own : "";
            }
        }
        return unit == null || unit.isEmpty() ? "Load" : "Load (" + unit + ")";
    }

    /** One decimal, as the tables show it, and never "-0.0"; empty where there is no number. */
    private String number(double value) {
        if (!Double.isFinite(value)) {
            return "";
        }
        String text = String.format(Locale.ROOT, "%.1f", value);
        return number(text.equals("-0.0") ? "0.0" : text);
    }

    private String number(String text) {
        return decimalComma ? text.replace('.', ',') : text;
    }

    private void line(StringBuilder text, String... fields) {
        for (int i = 0; i < fields.length; i++) {
            if (i > 0) {
                text.append(separator);
            }
            text.append(field(fields[i]));
        }
        text.append(END);
    }

    /** In quotes where it would break the line up otherwise. */
    String field(String text) {
        return text.indexOf(separator) < 0 && text.indexOf('"') < 0 && text.indexOf('\n') < 0 && text.indexOf('\r') < 0
            ? text : '"' + text.replace("\"", "\"\"") + '"';
    }

    /**
     * Writes the file, off the EDT. It is written beside its place first and then put there in one step: a write that
     * fails leaves nothing behind, and the file that was there before as it was. The report has the rights any new file
     * of this folder gets.
     */
    void write(File file) throws IOException {
        if (!ready()) {
            throw new IllegalStateException("No report to save");
        }
        Path target = file.toPath().toAbsolutePath();
        Path part = part(target);
        try {
            Files.write(part, csv.getBytes(StandardCharsets.UTF_8));
            Files.move(part, target, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(part);
        }
    }

    /** A new, empty file beside the target. One made as a temporary file could be read by its owner alone. */
    private static Path part(Path target) throws IOException {
        for (int i = 1; ; i++) {
            try {
                return Files.createFile(target.resolveSibling(".ve-report_" + i + ".tmp"));
            } catch (FileAlreadyExistsException e) {
                // Another report is being written, or a console that ended left its file here: the next name.
            }
        }
    }
}
