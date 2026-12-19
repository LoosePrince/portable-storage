package com.portablestorage.testing;

public enum WarehouseTrial {
    BASELINE("baseline", 60, 0, 0),
    COMPONENTS("components", 0, 1, 100_000),
    SOAK("soak", 30 * 60, 10, 2_000),
    ENDURANCE("endurance", 8 * 60 * 60, 10, 2_000),
    WINDOW("window", 0, 0, 0),
    GAMEPLAY("gameplay", 0, 0, 0),
    MULTIPLAYER("multiplayer", 0, 0, 0);

    public final String id;
    final int seconds, owners, rowsPerOwner;

    WarehouseTrial(String id, int seconds, int owners, int rowsPerOwner) {
        this.id = id;
        this.seconds = seconds;
        this.owners = owners;
        this.rowsPerOwner = rowsPerOwner;
    }

    boolean manual() { return ordinal() >= WINDOW.ordinal(); }
    boolean isolated() { return owners > 0; }
    public String key() { return "item.portablestorage.trial_" + id; }
}
