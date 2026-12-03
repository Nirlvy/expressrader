package com.expressradar.hyper

import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import com.expressradar.hyper.data.local.ExpressDatabase
import com.expressradar.hyper.data.local.MIGRATION_1_2
import com.expressradar.hyper.data.local.MIGRATION_2_3
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
@SQLiteMode(SQLiteMode.Mode.LEGACY)
class V3RoomMigrationTest {
    @Test fun v1UpgradePreservesParcelHistoryAndIndependentSameCodeRecords() = checkUpgrade(1)
    @Test fun v2UpgradePreservesSourceAndInitializesRevision() = checkUpgrade(2)

    private fun checkUpgrade(version: Int) = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val name = "parcel-v$version-upgrade.db"
        val schema = requireNotNull(javaClass.getResourceAsStream("/${ExpressDatabase::class.java.canonicalName}/$version.json"))
            .bufferedReader().use { JSONObject(it.readText()).getJSONObject("database") }
        val config = SupportSQLiteOpenHelper.Configuration.builder(app).name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(version) {
                override fun onCreate(db: SupportSQLiteDatabase) {
                    val entities = schema.getJSONArray("entities")
                    for (index in 0 until entities.length()) {
                        val entity = entities.getJSONObject(index)
                        val table = entity.getString("tableName")
                        db.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                        val indices = entity.getJSONArray("indices")
                        for (i in 0 until indices.length()) {
                            db.execSQL(indices.getJSONObject(i).getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                        }
                    }
                    val setup = schema.getJSONArray("setupQueries")
                    for (index in 0 until setup.length()) db.execSQL(setup.getString(index))
                }

                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) =
                    error("Fixture must start with the exported schema")
            }).build()
        try {
            FrameworkSQLiteOpenHelperFactory().create(config).use {
                V3MigrationFixture.seed(it.writableDatabase)
                if (version == 2) it.writableDatabase.execSQL(
                    "UPDATE parcels SET sourceAppPackage = 'com.cainiao.wireless' WHERE parcelId = 'notice'"
                )
            }
            val upgraded = Room.databaseBuilder(app, ExpressDatabase::class.java, name).addMigrations(MIGRATION_1_2, MIGRATION_2_3).build()
            try {
                V3MigrationFixture.checkUpgrade(upgraded, hasSourcePackage = version == 2)
            } finally {
                upgraded.close()
            }
        } finally {
            app.deleteDatabase(name)
        }
        Unit
    }
}
