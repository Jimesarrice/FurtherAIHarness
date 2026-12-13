package dev.aiharness.core.data.di

import android.content.Context
import androidx.room.Room
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dev.aiharness.core.data.db.AiHarnessDatabase
import dev.aiharness.core.data.db.AssistantDao
import dev.aiharness.core.data.db.EventLog
import dev.aiharness.core.data.db.ModelDao
import dev.aiharness.core.data.db.ProviderDao
import dev.aiharness.core.data.db.SessionDao
import dev.aiharness.core.data.repo.AssistantRepository
import dev.aiharness.core.data.repo.LibraryRepository
import dev.aiharness.core.data.repo.ProviderRepository
import dev.aiharness.core.data.repo.SessionRepository
import dev.aiharness.core.data.security.KeystoreSecretVault
import dev.aiharness.core.data.security.SecretVault
import dev.aiharness.core.data.session.RoomEventStore
import dev.aiharness.core.data.settings.ProviderGenerationSettings
import dev.aiharness.core.data.settings.SettingsStore
import dev.aiharness.core.data.todo.RoomTodoRepository
import dev.aiharness.core.data.todo.TodoRepository
import dev.aiharness.core.data.todo.TodoReminders
import dev.aiharness.core.data.workspace.RoomWorkspaceStore
import dev.aiharness.core.session.EventStore
import dev.aiharness.core.workspace.WorkspaceStore
import javax.inject.Singleton

/**
 * 数据层单例装配。
 *
 * 刻意**不加** fallbackToDestructiveMigration：计划书 §5 要求迁移全量手写 + 测试，
 * 缺迁移时应当当场抛 IllegalStateException 暴露问题，而不是静默清库丢掉用户会话。
 * v1 无迁移需求；v2 起每次改表都要在这里补 addMigrations(...)。
 */
@Module
@InstallIn(SingletonComponent::class)
object DataModule {

    @Provides
    @Singleton
    fun database(@ApplicationContext context: Context): AiHarnessDatabase =
        Room.databaseBuilder(context, AiHarnessDatabase::class.java, AiHarnessDatabase.NAME)
            .addMigrations(*AiHarnessDatabase.ALL_MIGRATIONS)
            .build()

    @Provides
    @Singleton
    fun todoRepository(db: AiHarnessDatabase): TodoRepository = RoomTodoRepository(db)

    @Provides
    @Singleton
    fun todoReminders(db: AiHarnessDatabase, repository: TodoRepository): TodoReminders = TodoReminders(db, repository)

    @Provides
    @Singleton
    fun eventLog(db: AiHarnessDatabase): EventLog = EventLog(db)

    @Provides
    @Singleton
    fun settingsStore(@ApplicationContext context: Context): SettingsStore =
        SettingsStore.create(context)

    @Provides
    @Singleton
    fun secretVault(@ApplicationContext context: Context): SecretVault =
        KeystoreSecretVault(context)

    @Provides
    @Singleton
    fun roomEventStore(db: AiHarnessDatabase): RoomEventStore = RoomEventStore(db)

    /** 聊天层只依赖契约；Room 实现可随时替换（测试/桌面）。 */
    @Provides
    @Singleton
    fun eventStore(store: RoomEventStore): EventStore = store

    @Provides
    @Singleton
    fun providerRepository(
        providerDao: ProviderDao,
        modelDao: ModelDao,
        vault: SecretVault,
        settings: SettingsStore,
        @ApplicationContext context: Context,
    ): ProviderRepository = ProviderRepository(
        providerDao, modelDao, vault, settings = settings,
        generationSettings = ProviderGenerationSettings.create(context),
    )

    @Provides
    @Singleton
    fun sessionRepository(db: AiHarnessDatabase,handler:dev.aiharness.core.data.repo.SessionDeletionHandler): SessionRepository =
        SessionRepository(db,deletionHandler=handler)

    @Provides
    @Singleton
    fun roomWorkspaceStore(db: AiHarnessDatabase): RoomWorkspaceStore = RoomWorkspaceStore(db)

    @Provides
    @Singleton
    fun assistantRepository(assistantDao: AssistantDao): AssistantRepository =
        AssistantRepository(assistantDao)

    @Provides
    @Singleton
    fun libraryRepository(db: AiHarnessDatabase): LibraryRepository = LibraryRepository(db)

    @Provides fun providerDao(db: AiHarnessDatabase) = db.providerDao()
    @Provides fun modelDao(db: AiHarnessDatabase) = db.modelDao()
    @Provides fun assistantDao(db: AiHarnessDatabase) = db.assistantDao()
    @Provides fun sessionDao(db: AiHarnessDatabase) = db.sessionDao()
    @Provides fun eventDao(db: AiHarnessDatabase) = db.eventDao()
    @Provides fun documentDao(db: AiHarnessDatabase) = db.documentDao()
    @Provides fun meetingDao(db: AiHarnessDatabase) = db.meetingDao()
    @Provides fun libraryDao(db: AiHarnessDatabase) = db.libraryDao()
    @Provides fun downloadDao(db: AiHarnessDatabase) = db.downloadDao()
}