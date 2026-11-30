package lightning.dsp.interop.fusionmode

import java.io.InterruptedIOException
import java.io.InputStream
import org.junit.Test

class FusionModeProcessStreamDrainerTest {
    @Test fun interruptedPipeReadDoesNotEscapeWorkerThread() {
        val interrupted = object : InputStream() {
            override fun read(): Int = throw InterruptedIOException("read interrupted by close")
        }
        FusionModeProcessStreamDrainer.drain(interrupted)
    }
}
