package com.deepstudent.app.storage

import android.content.Context
import android.util.Log
import com.deepstudent.app.graph.MainProcessResources
import com.deepstudent.app.storage.agentworkspace.SqlAgentWorkspace
import com.deepstudent.core.common.id.Digests
import com.deepstudent.core.common.id.ResourceId
import com.deepstudent.core.common.logging.Logger
import com.deepstudent.core.common.time.SystemWallClock
import com.deepstudent.features.chat.api.ChatRepository
import com.deepstudent.features.chat.api.ChatUsageDailyReader
import com.deepstudent.features.chat.backend.application.ChatRunBudgetPolicy
import com.deepstudent.features.chat.data.SqlChatContextHistoryReader
import com.deepstudent.features.chat.data.SqlChatRepository
import com.deepstudent.features.chat.data.SqlChatUsageDailyReader
import com.deepstudent.features.notes.api.MemoryNotes
import com.deepstudent.features.notes.api.Notes
import com.deepstudent.features.notes.backend.application.NotesService
import com.deepstudent.features.notes.data.NoteResourceWriter
import com.deepstudent.features.notes.data.NoteTaskCancellations
import com.deepstudent.features.notes.data.SqlNoteRepository
import com.deepstudent.features.notes.data.SqlNoteTaskStore
import com.deepstudent.features.workspace.api.agent.AgentWorkspace
import com.deepstudent.platform.database.BundledMigrationSource
import com.deepstudent.platform.database.DatabaseRegistry
import com.deepstudent.platform.database.MigrationMaintenance
import com.deepstudent.platform.database.SharedDatabase
import com.deepstudent.platform.database.SqlDatabase
import com.deepstudent.platform.network.NetworkTransport
import com.deepstudent.platform.network.OkHttpNetworkTransport
import com.deepstudent.services.resources.api.Attachments
import com.deepstudent.services.resources.api.InlineNoteResource
import com.deepstudent.services.resources.api.WorkspaceFiles
import com.deepstudent.services.resources.api.assets.AssetLedger
import com.deepstudent.services.resources.backend.AttachmentService
import com.deepstudent.services.resources.data.SqlAttachmentRepository
import com.deepstudent.services.resources.data.SqlInlineResourceWriter
import java.io.File

/** Main-process composition only. Domain consumers receive the narrow public ports. */
internal class MainStorageResources private constructor(
    private val database: SqlDatabase,
    private val notePorts: MainNotePorts,
    private val assetPorts: MainAssetPorts,
    val network: NetworkTransport,
    private val syncDatabases: MainSyncDatabases,
    private val slot: StorageSlot,
    private val syncContext: Context,
) : MainProcessResources {
    override val description: String = "main-storage"
    private val chatStorage = SqlChatRepository(
        database = ::chatDatabase,
        logger = AndroidOperationLogger,
        budgetPolicy = ChatRunBudgetPolicy,
    )
    val chatRepository: ChatRepository get() = chatStorage
    val chatContextHistory = SqlChatContextHistoryReader(::chatDatabase)
    internal val chatTurns get() = chatStorage.turns
    private val chatUsageReader = SqlChatUsageDailyReader(::chatUsageDatabase, AndroidOperationLogger)
    val chatUsageDays: ChatUsageDailyReader get() = chatUsageReader
    val notes: Notes get() = notePorts.notes
    val memoryNotes: MemoryNotes get() = notePorts.memory
    val noteTasks: SqlNoteTaskStore get() = notePorts.tasks
    val noteCancellations: NoteTaskCancellations get() = notePorts.cancellations
    val attachments: Attachments get() = assetPorts.attachments
    val attachmentStreams: com.deepstudent.services.resources.api.AttachmentStreams get() = assetPorts.attachments
    val documentTransfers: MainDocumentTransfers get() = assetPorts.documentTransfers
    val workspaceFiles: WorkspaceFiles get() = assetPorts.workspaceFiles
    val agentWorkspace: AgentWorkspace get() = assetPorts.agentWorkspace
    val assetLedger: AssetLedger get() = assetPorts.ledger
    val capabilityEpochs get() = assetPorts.capabilityEpochs
    val activeRoot: File get() = slot.root

    internal fun chatDatabase(): SqlDatabase = syncDatabases.get(SharedDatabase.CHAT_V2)
    internal fun chatUsageDatabase(): SqlDatabase = syncDatabases.get(SharedDatabase.LLM_USAGE)
    internal fun databaseForSync(): SqlDatabase = database
    internal fun automationDatabase(): SqlDatabase = syncDatabases.get(SharedDatabase.MISTAKES)

    /** One a325 scheduler bound to this main-process owner and its existing WorkManager. */
    internal fun automationOwner(
        resources: com.deepstudent.app.runtime.MainRuntimeResources,
        reminders: com.deepstudent.platform.background.scheduling.RuntimeReminderScheduler,
        logger: Logger,
        actors: com.deepstudent.app.runtime.automation.MainAutomationActors,
    ): com.deepstudent.app.scheduling.automation.MainAutomationSchedules =
        com.deepstudent.app.scheduling.automation.MainAutomationSchedules(
            store = com.deepstudent.features.workflow.data.automation.SqlAutomationStore(
                { automationDatabase() },
                { java.time.ZoneId.systemDefault() },
                logger,
            ),
            wake = com.deepstudent.app.scheduling.automation.RuntimeAutomationWakeups(
                com.deepstudent.platform.background.scheduling.RuntimeWorkScheduler(syncContext),
            ),
            actions = com.deepstudent.app.scheduling.automation.MainAutomationActions(
                reminders,
                { databaseForSync() },
                logger,
                actors.actions,
            ),
            clock = SystemWallClock,
            zone = { java.time.ZoneId.systemDefault() },
            owner = resources.ownerId,
            scope = resources.scope,
        )

    /**
     * Per active-slot local model allowance under the app's no-backup root. The file name hashes the
     * canonical active slot, so a restored or switched slot never inherits another slot's allowance.
     */
    internal fun automationModelsFile(noBackupRoot: File): File {
        val slot = Digests.sha256HexUtf8(activeRoot.canonicalPath)
        return File(noBackupRoot, "automation-models/$slot.json")
    }

    internal fun vfsDatabase(): SqlDatabase = databaseForSync()

    internal fun incomingDecksDatabaseForSync(): SqlDatabase = syncDatabases.get(SharedDatabase.MISTAKES)
    internal fun allDatabasesForSync(): Map<SharedDatabase, SqlDatabase> = syncDatabases.all()

    override fun close() {
        // Release the chat lease before its borrowed VFS lease, and close all ports before unpinning the slot.
        slot.use { closeActiveResources() }
    }

    private fun closeActiveResources() = database.use {
        syncDatabases.use { network.use { assetPorts.close() } }
    }

    companion object {
        fun openManaged(context: Context, access: MainDataSpaceAccess): MainStorageResources =
            openActive(context, StorageSlot(access.activeRoot, null), access.migration, AndroidOperationLogger)

        /** Isolated owners (including fixtures) hold their own slot lease. */
        fun open(
            context: Context,
            maintenance: MigrationMaintenance? = null,
            assetLedgerLogger: Logger = AndroidOperationLogger,
        ): MainStorageResources {
            val access = MainDataSpaceAccess(context)
            try {
                return openActive(
                    context,
                    StorageSlot(access.activeRoot, access),
                    maintenance ?: access.migration,
                    assetLedgerLogger,
                )
            } catch (failure: Throwable) {
                runCatching { access.close() }.onFailure(failure::addSuppressed)
                throw failure
            }
        }

        private fun openActive(
            context: Context,
            slot: StorageSlot,
            maintenance: MigrationMaintenance,
            assetLedgerLogger: Logger,
        ): MainStorageResources {
            val active = slot.root
            val databases = File(active, "databases")
            check(databases.isDirectory || databases.mkdirs()) { "private database directory unavailable" }
            val database = maintenance.open()
            try {
                val notePorts = openNotePorts(database)
                val files = SqlAttachmentRepository(database, File(active, "vfs_blobs"), SystemWallClock)
                val attachments = AttachmentService(files, AndroidOperationLogger)
                val workspace =
                    SqlAgentWorkspace(database, files, File(active, "agent_workspace"), context.applicationInfo.uid, AndroidOperationLogger)
                val assetLedgerResources = MainAssetLedgerResources.open(context, active, database, assetLedgerLogger)
                return MainStorageResources(
                    database,
                    notePorts,
                    MainAssetPorts(attachments, MainDocumentTransfers(context, attachments), assetLedgerResources, files, workspace),
                    OkHttpNetworkTransport { event ->
                        Log.i(
                            "DstuNetwork",
                            "owner=${event.owner} correlationId=${event.correlationId} " +
                                "state=${event.phase} elapsedMs=${event.elapsedMillis}",
                        )
                    },
                    MainSyncDatabases(database) { owner ->
                        DatabaseRegistry.openShared(
                            File(databases, "${owner.id}.db"),
                            owner,
                            BundledMigrationSource(context),
                            log = AndroidDatabaseLog,
                            migrationLog = AndroidMigrationLog,
                        )
                    },
                    slot,
                    context.applicationContext,
                )
            } catch (failure: Exception) {
                database.close()
                throw failure
            }
        }

        private fun openNotePorts(database: SqlDatabase): MainNotePorts {
            val resources = SqlInlineResourceWriter()
            val writer = NoteResourceWriter { transaction, value ->
                resources.put(
                    transaction,
                    InlineNoteResource(
                        ResourceId.parse(value.resourceId),
                        value.noteId,
                        value.content,
                        value.nowMillis,
                    ),
                ).value
            }
            val noteRepository = SqlNoteRepository(database, writer, SystemWallClock)
            return MainNotePorts(
                NotesService(noteRepository, AndroidOperationLogger),
                noteRepository,
                SqlNoteTaskStore(database, noteRepository),
                NoteTaskCancellations(database),
            )
        }
    }
}

/** The attachment store, its document transfer adapter and asset inventory share VFS. */
private class MainAssetPorts(
    val attachments: AttachmentService,
    val documentTransfers: MainDocumentTransfers,
    private val ledgerResources: MainAssetLedgerResources,
    val workspaceFiles: WorkspaceFiles,
    val agentWorkspace: AgentWorkspace,
) : AutoCloseable {
    val ledger: AssetLedger get() = ledgerResources.ledger
    val capabilityEpochs get() = ledgerResources.capabilityEpochs
    override fun close() = ledgerResources.close()
}

private class StorageSlot(val root: File, private val owned: AutoCloseable?) : AutoCloseable {
    override fun close() {
        owned?.close()
    }
}

private class MainNotePorts(
    val notes: Notes,
    val memory: MemoryNotes,
    val tasks: SqlNoteTaskStore,
    val cancellations: NoteTaskCancellations,
)
