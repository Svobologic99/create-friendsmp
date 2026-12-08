package com.svobologicstudios.createfriendsmp.boot;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Result of the pack sync, read later by the in-game part of CreateFriendSMP. */
public final class BootStatus {
    public static volatile int added, updated, removed;
    public static volatile boolean restartNeeded;
    public static volatile String error;
    public static final List<String> resourcePacks = new CopyOnWriteArrayList<>();

    private BootStatus() {}

    public static String summary() {
        return added + " added, " + updated + " updated, " + removed + " removed"
                + (restartNeeded ? ", restart needed" : "")
                + (error != null ? ", error: " + error : "");
    }
}
