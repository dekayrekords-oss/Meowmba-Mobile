package com.example.meowmba

import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import androidx.activity.ComponentActivity
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.runner.AndroidJUnitRunner
import java.io.File

/** Explicit runner-only isolation: never invoke MeowmbaApp's recovery hooks or
 * MainActivity's workflows/routine initialization. Framework content providers
 * still initialize normally; tests do not claim process-wide storage quiescence.
 */
class AuditAcceptanceRunner : AndroidJUnitRunner() {
    override fun newApplication(cl: ClassLoader, className: String, context: Context): Application {
        check(context.packageName == Qa229DeviceGuard.PACKAGE)
        check(context.applicationInfo.flags and ApplicationInfo.FLAG_TEST_ONLY != 0)
        // This runs before providers/Application.onCreate. Fail closed if the
        // QA app has pending WorkManager work: its Startup provider could
        // otherwise reconcile or execute real jobs before a test-body guard.
        // Read only aggregate state, never inputs, outputs, IDs or user content.
        val root = File(context.applicationInfo.dataDir).canonicalFile
        for (relative in listOf("no_backup/androidx.work.workdb", "databases/androidx.work.workdb")) {
            val file = File(root, relative).canonicalFile
            check(file.path.startsWith(root.path + File.separator))
            if (file.isFile) {
                SQLiteDatabase.openDatabase(file.path, null,
                    SQLiteDatabase.OPEN_READONLY or SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { database ->
                    database.rawQuery("SELECT COUNT(*) FROM WorkSpec WHERE state NOT IN (2,3,5)", null).use { cursor ->
                        check(cursor.moveToFirst() && cursor.getLong(0) == 0L) {
                            "Audit acceptance requires an idle QA work queue; no jobs were cancelled or changed"
                        }
                    }
                }
            }
        }
        return super.newApplication(cl, Application::class.java.name, context)
    }

    override fun newActivity(cl: ClassLoader, className: String, intent: Intent): Activity {
        // QA is the phone's current HOME app. Android may relaunch it while a
        // headless LFM3 test replaces the application with an isolated one.
        // Keep that system/user launch inert instead of invoking real chat,
        // routine or preference initialization, or crashing the measurement.
        if (BuildConfig.QA_LFM3_CHAT && className == MainActivity::class.java.name &&
            intent.action == Intent.ACTION_MAIN &&
            (intent.hasCategory(Intent.CATEGORY_HOME) || intent.hasCategory(Intent.CATEGORY_LAUNCHER))) {
            return Lfm3InertHomeActivity()
        }
        check(className == MainActivity::class.java.name && intent.getBooleanExtra(HOST, false)) {
            "Audit runner refuses non-fixture Activity launch"
        }
        // Supported Instrumentation API: substitute a synthetic host in the same
        // target process without adding an exported Activity or app permission.
        return AuditUiHostActivity()
    }

    companion object { const val HOST = "com.example.meowmba.QA_AUDIT_SYNTHETIC_HOST" }
}

/** Exists only in the explicit acceptance runner; no app state or services. */
class Lfm3InertHomeActivity : Activity() {
    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(TextView(this).apply { text = "Meow QA: local model check running" })
    }
}

class AuditUiHostActivity : ComponentActivity() {
    internal var runtime: MainActivityRuntimeViewModel? = null
        private set

    override fun onCreate(savedInstanceState: android.os.Bundle?) {
        super.onCreate(savedInstanceState)
        resourcesFactory?.let { factory ->
            runtime = ViewModelProvider(this, object : ViewModelProvider.Factory {
                @Suppress("UNCHECKED_CAST")
                override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T {
                    creations++
                    return MainActivityRuntimeViewModel(factory(this@AuditUiHostActivity)) as T
                }
            })[MainActivityRuntimeViewModel::class.java]
            runtime!!.resources.attach(this)
        }
        // Lifecycle acceptance does not require Compose or its test-only ABI.
        setContentView(TextView(this).apply { text = "Synthetic audit acceptance host" })
    }

    override fun onDestroy() {
        runtime?.resources?.detach(this)
        super.onDestroy()
    }

    companion object {
        internal var resourcesFactory: ((AuditUiHostActivity) -> MainActivityRuntimeResources)? = null
        internal var creations = 0
    }
}
