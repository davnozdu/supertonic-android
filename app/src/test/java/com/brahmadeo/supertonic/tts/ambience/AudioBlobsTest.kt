package com.brahmadeo.supertonic.tts.ambience
import java.io.File
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AudioBlobsTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun equalAudioHasOnePhysicalBlobWithoutHardLinks() {
        val source=temp.newFile("source").apply { writeText("audio bytes") }
        val other=temp.newFile("other").apply { writeBytes(source.readBytes()) }
        val dir=temp.newFolder("blobs");val blob=File(dir,AudioBlobs.hash(source)+".m4a")
        AudioBlobs.publish(source,blob,false);AudioBlobs.publish(other,blob,false)
        assertEquals(1,dir.listFiles()!!.size);assertArrayEquals(source.readBytes(),blob.readBytes())
        assertTrue(source.isFile);assertTrue(other.isFile)
    }
    @Test fun movingLegacyCopiesPreservesContentAndRemovesDuplicates() {
        val a=temp.newFile("a").apply { writeText("same bytes") };val b=temp.newFile("b").apply { writeBytes(a.readBytes()) }
        val expected=a.readBytes();val blob=File(temp.newFolder("blobs"),AudioBlobs.hash(a)+".m4a")
        AudioBlobs.publish(a,blob,true);AudioBlobs.publish(b,blob,true)
        assertFalse(a.exists());assertFalse(b.exists());assertArrayEquals(expected,blob.readBytes())
    }
    @Test fun differentContentOfEqualSizeStaysSeparate() {
        val a=temp.newFile("a").apply { writeText("abcd") };val b=temp.newFile("b").apply { writeText("wxyz") }
        assertNotEquals(AudioBlobs.hash(a),AudioBlobs.hash(b))
    }
    @Test fun publishingCanonicalFileToItselfNeverDeletesIt() {
        val a=temp.newFile("a").apply { writeText("audio") };AudioBlobs.publish(a,a,true)
        assertEquals("audio",a.readText())
    }
}
