package com.brahmadeo.supertonic.tts.books.offline

import com.brahmadeo.supertonic.tts.llm.VoiceRole
import com.brahmadeo.supertonic.tts.llm.VoiceRolePlan
import com.brahmadeo.supertonic.tts.llm.VoiceRoleRange
import com.brahmadeo.supertonic.tts.llm.VoiceRoleText

/** Offline book analysis: inference is limited to two uninterrupted, explicitly introduced speakers.
 * Unnamed quoted speech and ambiguous changes of participants remain narration. No text is rewritten. */
object OfflineRoles {
    data class Person(val name:String,val gender:String,val lines:Int,val forms:List<String>)
    data class Result(val people:List<Person>,val plans:List<List<VoiceRoleText>>)
    fun analyze(paragraphs:List<String>,firstPerson:Boolean=true,check:()->Unit={}):Result {
        check()
        val text=paragraphs.joinToString("\n\n")
        require(text.length<=2_000_000) { "Автономный раздел больше 2 млн знаков: разделите книгу на части" }
        val result=DialogueAnalyzer2.analyze(text)
        check()
        val people=result.characters.filter { it.name!=DialogueAnalyzer2.HERO || !firstPerson }.map { c ->
            val sex=when(c.role) { DialogueAnalyzer2.Role.MALE->"m";DialogueAnalyzer2.Role.FEMALE->"f";else->"?" }
            val aliases=result.aliases.filterValues { it==c.name }.keys
            Person(c.name,sex,c.lines,(listOf(c.name)+DialogueAnalyzer2.nameForms(c.name,when(sex) { "m"->false;"f"->true;else->null })+aliases).distinct())
        }
        val known=people.associateBy { it.name }
        val spans=result.spans.sortedBy { it.start }
        var cursor=0;var offset=0
        val participants=linkedSetOf<String>()
        val plans=paragraphs.map { paragraph ->
            check()
            val end=offset+paragraph.length
            while(cursor<spans.size && spans[cursor].end<=offset) cursor++
            var j=cursor;val here=mutableListOf<DialogueAnalyzer2.Span>()
            while(j<spans.size && spans[j].start<end) { here+=spans[j];j++ }
            val speech=here.filter { it.role!=DialogueAnalyzer2.Role.NARRATOR && text.substring(maxOf(offset,it.start),minOf(end,it.end)).any(Char::isLetterOrDigit) }
            val remark=here.any { it.role==DialogueAnalyzer2.Role.NARRATOR && text.substring(maxOf(offset,it.start),minOf(end,it.end)).any(Char::isLetterOrDigit) }
            if(speech.isEmpty()) participants.clear()
            val explicit=if(remark) speech.mapNotNull { it.speaker }.toSet() else emptySet()
            participants+=explicit
            var unitOffset=offset
            val ranges=VoiceRolePlan.units(paragraph).mapIndexed { i,unit ->
                val at=unitOffset+unit.indexOfFirst(Char::isLetterOrDigit).coerceAtLeast(0)
                val span=here.firstOrNull { at>=it.start && at<it.end }
                val name=span?.speaker
                val allowed=name!=null && (name in explicit || participants.size==2 && name in participants)
                val hero=firstPerson && name==DialogueAnalyzer2.HERO
                val person=name?.let(known::get)
                val role=if(!allowed || hero || person==null) VoiceRole.AUTHOR else when(person.gender) {
                    "m"->VoiceRole.MALE;"f"->VoiceRole.FEMALE;else->VoiceRole.AUTHOR
                }
                unitOffset+=unit.length
                VoiceRoleRange(i,i+1,role,speaker=name.takeIf { role!=VoiceRole.AUTHOR })
            }
            offset=end+2
            VoiceRolePlan.render(paragraph,ranges) ?: listOf(VoiceRoleText(paragraph,VoiceRole.AUTHOR))
        }
        check()
        return Result(people,plans)
    }
}
