package com.expressradar.hyper

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.expressradar.hyper.data.local.ExpressDatabase
import com.expressradar.hyper.data.local.MIGRATION_1_2
import com.expressradar.hyper.data.local.MIGRATION_2_3
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class V3RoomMigrationInstrumentedTest {
    @get:Rule val helper = MigrationTestHelper(InstrumentationRegistry.getInstrumentation(), ExpressDatabase::class.java)

    @Test fun v1SchemaMigratesAndTheRealRepositoryReconcilesStoredParcels(): Unit = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val name = V3MigrationFixture.DB_NAME
        try {
            helper.createDatabase(name, 1).use(V3MigrationFixture::seed)
            helper.runMigrationsAndValidate(name, 3, true, MIGRATION_1_2, MIGRATION_2_3).close()
            val upgraded = Room.databaseBuilder(context, ExpressDatabase::class.java, name).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
            try {
                V3MigrationFixture.checkUpgrade(upgraded)
            } finally {
                upgraded.close()
            }
        } finally {
            context.deleteDatabase(name)
        }
    }
}
