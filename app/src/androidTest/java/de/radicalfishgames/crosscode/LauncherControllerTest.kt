package de.radicalfishgames.crosscode

import android.view.KeyEvent
import android.widget.Button
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Test

class LauncherControllerTest {
    @Test fun busyButtonIgnoresAnotherPressAndHeldButtonDoesNotRestartWork() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val press = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BUTTON_A)
        var starts = 0
        instrumentation.runOnMainSync {
            val button = Button(instrumentation.targetContext)
            button.setOnClickListener {
                starts++
                it.isEnabled = false
            }
            button.activateFromController(press)
            button.activateFromController(press)
            assertEquals(1, starts)

            button.isEnabled = true
            button.activateFromController(KeyEvent.changeTimeRepeat(press, press.eventTime + 500, 1))
            assertEquals(1, starts)
            button.activateFromController(press)
            assertEquals(2, starts)
        }
    }
}
