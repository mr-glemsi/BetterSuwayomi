package suwayomi.tachidesk.graphql

import kotlinx.coroutines.runBlocking
import suwayomi.tachidesk.graphql.types.WebUIFlavor
import suwayomi.tachidesk.server.util.WebInterfaceManager
import suwayomi.tachidesk.test.ApplicationTest
import kotlin.test.Test
import kotlin.test.assertEquals

class CustomWebUIUpdateTest : ApplicationTest() {
    @Test
    fun `custom bundles keep their revision without an upstream update check`() =
        runBlocking {
            assertEquals(
                "r3607" to false,
                WebInterfaceManager.isUpdateAvailable(WebUIFlavor.CUSTOM, "r3607", raiseError = true),
            )
        }
}
