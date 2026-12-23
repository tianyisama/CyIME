package com.kingzcheung.xime.settings

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class PortableUserDbTest {
    private fun db(name: String = "cyime", header: String = name) = PortableUserDb(name,
        "# Rime user dictionary\n#@/db_name\t$header\n#@/db_type\tuserdb\n#@/tick\t20\n" +
            "dong jing \t东京\tc=13 d=1 t=18\nji \t𠮷\tc=-3 d=1.8e-08 t=9\n")

    @Test fun matchesDesktopAliasesAndKeepsUnknownCodeSystemsOut() {
        val supported = listOf(db(header = "cyime.userdb.txt"), db("wubi86"), db("cyime_cangjie"), db("cyime_quick"))
        assertEquals(supported, PortableUserDb.validate(supported + db("other")))
        val old = PortableUserDb("cyime", "# Rime user dictionary\r\n#@/db_name\tcyime.userdb\r\nni hao \t你好\tc=3\r\n")
        assertEquals(listOf(old), PortableUserDb.validate(listOf(old)))
    }

    @Test fun portableExportStripsOnlyValidatedPhoneInitials() {
        val legacy = db().let { it.copy(snapshot = it.snapshot.replace("t=18", "t=18 l=2.75")
            .replace("东京", "东京 i=literal").replace("\n", "\r\n")) }
        val rich = legacy.copy(snapshot = legacy.snapshot.replace("l=2.75", "l=2.75 i=dj:18,@:12,+:9,dj:2,dj:0"))
        assertEquals(listOf(rich), PortableUserDb.validate(listOf(rich)))
        assertEquals(listOf(legacy), PortableUserDb.forExport(listOf(rich)))
        assertEquals(listOf(legacy), PortableUserDb.forExport(listOf(legacy)))
        val limit = "bcdfghjklmnp:10,".repeat(47) + "bcdfghjklmnp:100"
        assertEquals(768, limit.length)
        val max = db().let { it.copy(snapshot = it.snapshot.replace("t=18", "t=18 i=$limit")) }
        assertEquals(listOf(db()), PortableUserDb.forExport(listOf(max)))
    }

    @Test fun malformedInitialHistoryIsRejectedBeforeProjection() {
        val normal = db()
        for (value in listOf("", "d:1", "bcdfghjklmnpq:1", "da:1", "DJ:1", "dj:", "dj:-1", "dj:+1",
            "dj:1e4", "dj:18446744073709551616", "dj:1,", ",dj:1", "dj:1,,sh:2", "dj:1 i=sh:2",
            "dj:1 x=extra", "dj:1\ninjected", "bcdfghjklmnp:10,".repeat(47) + "bcdfghjklmnp:1000")) {
            val bad = normal.copy(snapshot = normal.snapshot.replace("t=18", "t=18 l=2 i=$value"))
            assertThrows(value, IllegalArgumentException::class.java) { PortableUserDb.forExport(listOf(bad)) }
        }
        val wrongSchema = db("wubi86").let { it.copy(snapshot = it.snapshot.replace("t=18", "t=18 i=dj:18")) }
        assertThrows(IllegalArgumentException::class.java) { PortableUserDb.validate(listOf(wrongSchema)) }
    }

    @Test fun invalidNamesMetadataRowsAndDuplicatesAreRejectedBeforeMutation() {
        val valid = db()
        fun broken(from: String, to: String) = valid.copy(snapshot = valid.snapshot.replace(from, to))
        for (bad in listOf(
            db("../outside"), db(header = "cyime.userdb/../other"), db(header = "wubi86"),
            broken("cyime", "cyime\n#@/db_name\tcyime"), broken("cyime", "cyime\r../other"),
            broken("#@/db_name", "# no comment\n#@/db_name"), broken("userdb", "tabledb"),
            broken("东京", "东\u0000京"), broken("东京", "东\u001a京"), broken("c=13", "c=-2147483648"),
            broken("d=1 ", "d=Infinity "), broken("c=13", "c=?"), broken("dong jing ", "\u0001/db_name"),
        )) assertThrows(IllegalArgumentException::class.java) { PortableUserDb.validate(listOf(bad)) }
        for (other in listOf(valid, db("CYIME"), db("rime_ice"))) {
            assertThrows(IllegalArgumentException::class.java) { PortableUserDb.validate(listOf(valid, other)) }
            assertThrows(IllegalArgumentException::class.java) { PortableUserDb.validate(listOf(other, valid)) }
        }
    }
}
