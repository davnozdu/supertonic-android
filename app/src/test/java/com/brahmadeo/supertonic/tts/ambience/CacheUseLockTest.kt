package com.brahmadeo.supertonic.tts.ambience
import java.io.File
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CacheUseLockTest {
    @get:Rule val temp=TemporaryFolder()
    @Test fun trimmingWaitsForTheLastLocalUser() {
        val lease=CacheUseLock(temp.newFile());lease.acquire();lease.acquire()
        try { assertNull(lease.exclusive { true });lease.release();assertNull(lease.exclusive { true }) }
        finally { lease.release() }
        assertEquals(true,lease.exclusive { true })
    }
    @Test(timeout=20000) fun trimmingWaitsForASeparateProcess() {
        val file=temp.newFile()
        val cp=listOf(System.getProperty("java.class.path"),CacheUseLock::class.java,CacheLeaseChild::class.java,kotlin.Unit::class.java)
            .map { if(it is Class<*>) it.protectionDomain.codeSource.location.toURI().path else it.toString() }.joinToString(File.pathSeparator)
        val child=ProcessBuilder(File(System.getProperty("java.home"),"bin/java").path,"-cp",cp,
            CacheLeaseChild::class.java.name,file.path).redirectErrorStream(true).start()
        try {
            val reader = child.inputStream.bufferedReader()
            assertEquals("READY",generateSequence { reader.readLine() }.firstOrNull { it == "READY" })
            assertNull(CacheUseLock(file).exclusive { true })
            child.outputStream.write(10);child.outputStream.flush()
            assertTrue(child.waitFor(10,TimeUnit.SECONDS));assertEquals(0,child.exitValue())
            assertEquals(true,CacheUseLock(file).exclusive { true })
        } finally { child.destroyForcibly() }
    }
}
object CacheLeaseChild {
    @JvmStatic fun main(args:Array<String>) {
        val lease=CacheUseLock(File(args[0]));lease.acquire()
        try { println("READY");System.out.flush();System.`in`.read() } finally { lease.release() }
    }
}
