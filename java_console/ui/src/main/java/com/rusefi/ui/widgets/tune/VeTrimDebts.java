package com.rusefi.ui.widgets.tune;

import com.rusefi.core.preferences.storage.Node;
import org.jetbrains.annotations.Nullable;

import java.util.HashMap;
import java.util.Map;

/**
 * [tag:ve_trim_debt_ecu] The records of moved learned trims ({@link VeTrimDebt}), one per ECU, in the feature's
 * settings node. What an ECU's flash holds is the business of that ECU alone, so nothing that happens on another one
 * with the same firmware may read, change or replace its record. The ECU is known by its chip ({@link VeEcuWatch}), not
 * by its tune, which may be a copy. An ECU that tells no chip id has the record {@link VeTrimDebt#NODE}, which it
 * shares with all others like it, and with older consoles, which know no other.
 */
final class VeTrimDebts {
    /** The ECU that does not tell who it is. */
    static final String UNNAMED = "";
    /** The child of the feature's settings node that holds a record per named ECU. */
    static final String NODE = "ltft_debts";
    private final Node settings;

    VeTrimDebts(Node settings) {
        this.settings = settings;
    }

    /** The saved record of this ECU, or null when there is none or it cannot be read; nothing is created. */
    @Nullable
    VeTrimDebt load(String ecu) {
        Node node = stored(ecu);
        VeTrimDebt debt = node == null ? null : VeTrimDebt.load(node);
        if (debt != null) {
            debt.ecu = ecu;
        }
        return debt;
    }

    /** Something is saved for this ECU that {@link #load} cannot read. */
    boolean damaged(String ecu) {
        Node node = stored(ecu);
        return node == null ? parent(ecu).containsKey(key(ecu)) : VeTrimDebt.damaged(node);
    }

    /**
     * Saves a {@link VeTrimDebt#stamped} record for the ECU it is about, whichever is connected.
     * @return whether that changed anything
     */
    boolean save(VeTrimDebt debt) {
        Node node = stored(debt.ecu);
        if (node == null) {
            Node parent = debt.ecu.equals(UNNAMED) ? settings : child(settings, NODE);
            node = child(parent, key(debt.ecu));
        }
        Map<String, Object> before = new HashMap<>(node.getConfig());
        debt.saveTo(node);
        return !before.equals(node.getConfig());
    }

    /**
     * Nothing is known of this ECU any more.
     * @return whether that changed anything
     */
    boolean clear(String ecu) {
        Node node = stored(ecu);
        if (node != null && ecu.equals(UNNAMED)) {
            boolean held = !node.getConfig().isEmpty();
            VeTrimDebt.clear(node);
            return held;
        }
        return parent(ecu).remove(key(ecu)) != null;
    }

    @Nullable
    private Node stored(String ecu) {
        Object node = parent(ecu).get(key(ecu));
        return node instanceof Node ? (Node) node : null;
    }

    /** What the parent of this ECU's node holds; an empty map that goes nowhere when there is none. */
    private Map<String, Object> parent(String ecu) {
        if (ecu.equals(UNNAMED)) {
            return settings.getConfig();
        }
        Object named = settings.getConfig().get(NODE);
        return named instanceof Node ? ((Node) named).getConfig() : new HashMap<>();
    }

    private static String key(String ecu) {
        return ecu.equals(UNNAMED) ? VeTrimDebt.NODE : ecu;
    }

    /** The child, made anew where something else than a node has its name. */
    private static Node child(Node parent, String name) {
        if (!(parent.getConfig().get(name) instanceof Node)) {
            parent.getConfig().remove(name);
        }
        return parent.getChild(name);
    }
}
