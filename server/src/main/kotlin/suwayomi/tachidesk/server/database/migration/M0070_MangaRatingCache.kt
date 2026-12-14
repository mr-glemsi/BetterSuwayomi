package suwayomi.tachidesk.server.database.migration

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import de.neonew.exposed.migrations.helpers.SQLMigration

/**
 * Stores persisted community manga ratings for library filtering, sorting, and cover badges.
 */
@Suppress("ClassName", "unused")
class M0070_MangaRatingCache : SQLMigration() {
    override val sql =
        """
        CREATE TABLE IF NOT EXISTS MANGARATING (
            MANGA INT NOT NULL PRIMARY KEY,
            PROVIDER VARCHAR(64),
            ICON_URL VARCHAR(256),
            SCORE DOUBLE PRECISION,
            MAX_SCORE INT,
            NORMALIZED_SCORE DOUBLE PRECISION,
            DISPLAY_SCORE VARCHAR(32),
            VOTE_COUNT INT,
            URL VARCHAR(1024),
            MATCHED_TITLE VARCHAR(512),
            FETCHED_AT BIGINT NOT NULL,
            FOREIGN KEY (MANGA) REFERENCES MANGA(ID) ON DELETE CASCADE
        );
        CREATE INDEX IF NOT EXISTS mangarating_normalized_score ON MANGARATING (NORMALIZED_SCORE);
        """.trimIndent()
}
