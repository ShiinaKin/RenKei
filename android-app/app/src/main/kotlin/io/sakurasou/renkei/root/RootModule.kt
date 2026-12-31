package io.sakurasou.renkei.root

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class RootModule {
    @Binds
    @Singleton
    abstract fun bindRootShell(impl: SuRootShell): RootShell

    @Binds
    @Singleton
    abstract fun bindKeepAliveEnvironment(impl: AndroidKeepAliveEnvironment): KeepAliveEnvironment

    @Binds
    @Singleton
    abstract fun bindKeepAlivePreferenceStore(impl: SettingsKeepAlivePreferenceStore): KeepAlivePreferenceStore
}
