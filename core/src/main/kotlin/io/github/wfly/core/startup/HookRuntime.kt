package io.github.wfly.core.startup

object HookRuntime {
    private val coordinator = HookInstallCoordinator()

    fun tryPrepareDexKit(): Boolean = coordinator.tryPrepareDexKit()

    fun tryInstallHooks(): Boolean = coordinator.tryInstallHooks()

    fun reset() {
        coordinator.reset()
    }
}
