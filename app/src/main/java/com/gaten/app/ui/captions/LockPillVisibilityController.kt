package com.gaten.app.ui.captions

internal const val LockPillAutoHideDelayMs = 3000L

internal interface LockPillTimer {
    fun schedule(delayMs: Long, action: () -> Unit): Cancellable

    fun interface Cancellable {
        fun cancel()
    }
}

internal data class LockPillPolicyInput(
    val activeSession: Boolean,
    val boxLocked: Boolean,
    val showLockPill: Boolean,
    val silenceDetected: Boolean,
    val touchExplorationEnabled: Boolean
)

internal class LockPillVisibilityController(
    private val timer: LockPillTimer,
    private val autoHideDelayMs: Long = LockPillAutoHideDelayMs,
    private val onVisibilityChanged: (Boolean) -> Unit = {}
) {
    var isVisible: Boolean = false
        private set

    private var currentInput = InactiveInput
    private var hideTask: LockPillTimer.Cancellable? = null

    fun update(input: LockPillPolicyInput) {
        val wasEligible = isEligible(currentInput)
        val wasPinned = isPinned(currentInput)
        currentInput = input

        if (!isEligible(input)) {
            cancelHideTimer()
            setVisible(false)
            return
        }

        if (isPinned(input)) {
            cancelHideTimer()
            setVisible(true)
            return
        }

        if (!wasEligible) {
            setVisible(true)
            armHideTimer()
        } else if (wasPinned && isVisible) {
            armHideTimer()
        }
    }

    fun onScreenTap() {
        if (!isEligible(currentInput)) return
        setVisible(true)
        if (isPinned(currentInput)) {
            cancelHideTimer()
        } else {
            armHideTimer()
        }
    }

    fun reset() {
        cancelHideTimer()
        currentInput = InactiveInput
        setVisible(false)
    }

    private fun isEligible(input: LockPillPolicyInput): Boolean =
        input.activeSession && input.boxLocked && input.showLockPill

    private fun isPinned(input: LockPillPolicyInput): Boolean =
        input.silenceDetected || input.touchExplorationEnabled

    private fun armHideTimer() {
        cancelHideTimer()
        lateinit var task: LockPillTimer.Cancellable
        task = timer.schedule(autoHideDelayMs) {
            if (hideTask === task) {
                hideTask = null
                if (isEligible(currentInput) && !isPinned(currentInput)) {
                    setVisible(false)
                }
            }
        }
        hideTask = task
    }

    private fun cancelHideTimer() {
        hideTask?.cancel()
        hideTask = null
    }

    private fun setVisible(next: Boolean) {
        if (isVisible == next) return
        isVisible = next
        onVisibilityChanged(next)
    }

    private companion object {
        val InactiveInput = LockPillPolicyInput(
            activeSession = false,
            boxLocked = false,
            showLockPill = false,
            silenceDetected = false,
            touchExplorationEnabled = false
        )
    }
}
