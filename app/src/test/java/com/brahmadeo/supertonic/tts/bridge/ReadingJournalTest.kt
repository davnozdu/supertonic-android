package com.brahmadeo.supertonic.tts.bridge

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReadingJournalTest {
    private fun j(s: String) = JSONObject(s.replace('\'', '"'))

    @Test fun placeOfTheSameTaleIsReplacedAndTheRestIsKept() {
        var l = ReadingJournal.merged(emptyList(), j("{'id':'t1','title':'Колобок','voice':'v','place':'p1','percent':10,'text':'жил'}"), "k", 1)!!
        l = ReadingJournal.merged(l, j("{'file':'/b.epub','title':'Идиот','place':'q'}"), "k", 2)!!
        l = ReadingJournal.merged(l, j("{'id':'t1','place':'p2','percent':140}"), "k", 3)!!
        assertEquals(2, l.size); assertEquals("p2", l[0].getString("place")); assertEquals("v", l[0].getString("voice")); assertEquals("Колобок", l[0].getString("title"))
        assertEquals("жил", l[0].getString("text")); assertEquals(100, l[0].getInt("percent")); assertEquals("Идиот", l[1].getString("title"))
        // «конец»: место можно стереть пустой строкой.
        assertEquals("", ReadingJournal.merged(l, j("{'id':'t1','place':'','state':'ended'}"), "k", 4)!![0].optString("place"))
    }

    @Test fun findsByNameAndLast() {
        val l = (1..70).fold(emptyList<JSONObject>()) { a, i -> ReadingJournal.merged(a, j("{'file':'/$i','title':'Книга $i'}"), "k", i.toLong())!! }
        assertEquals(ReadingJournal.MAX, l.size); assertEquals("/70", ReadingJournal.find(l, j("{}"))!!.getString("file"))
        assertEquals("/69", ReadingJournal.find(l, j("{'title':'книга 69'}"))!!.getString("file"))
        assertNull(ReadingJournal.find(l, j("{'file':'/нет'}"))); assertNull(ReadingJournal.merged(l, j("{'percent':1}"), "k", 1)); assertEquals(0, ReadingJournal.parse("мусор").size)
    }
}
