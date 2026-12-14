package suwayomi.tachidesk.server.database.migration

/*
 * Copyright (C) Contributors to the Suwayomi project
 *
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/. */

import de.neonew.exposed.migrations.helpers.SQLMigration

/**
 * Persists vertical scroll progress within a chapter's current page (0.0..1.0).
 */
@Suppress("ClassName", "unused")
class M0069_LastPageOffset : SQLMigration() {
    override val sql =
        """
        ALTER TABLE CHAPTERUSER ADD COLUMN IF NOT EXISTS LAST_PAGE_OFFSET DOUBLE PRECISION DEFAULT 0 NOT NULL;
        """.trimIndent()
}
