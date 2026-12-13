/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 */

import java.nio.file.Path;

// Source-file launcher for TestProfile.ps1. Allow H2 and the server's shutdown hooks to finish.
class ProfileServer {
    public static void main(String[] args) throws java.io.IOException {
        if (args.length < 1) {
            throw new IllegalArgumentException("Expected profiles root directory argument");
        }
        var root = Path.of(System.getProperty("suwayomi.tachidesk.config.server.rootDir")).toRealPath();
        var profiles = Path.of(args[0]).toRealPath();
        if (!profiles.equals(root.getParent()) || !profiles.endsWith(".test-profiles")
                || !root.resolve("database.mv.db").toRealPath().getParent().equals(root)) {
            throw new IllegalStateException("Expected an isolated test database");
        }
        var stop = root.resolve("stop.request").toFile();
        Thread.ofPlatform().daemon().start(() -> {
            try {
                while (stop.length() == 0) Thread.sleep(500);
                System.exit(0);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        suwayomi.tachidesk.MainKt.main();
    }
}
