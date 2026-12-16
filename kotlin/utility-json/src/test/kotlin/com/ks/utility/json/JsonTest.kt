@file:OptIn(KsUtilityInternal::class)

package com.ks.utility.json

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class JsonTest {
    @Test
    fun readsValuesAndKeepsNumbersAsText() {
        val v = Json.parse(""" {"a": [1.50, true, null, "x\n"]} """) as Map<*, *>
        val a = v["a"] as List<*>
        assertEquals("1.50", (a[0] as Json.JsonNumber).text)
        assertEquals(listOf(true, Unit, "x\n"), a.drop(1))
    }

    @Test
    fun refusesWhatIsNotJson() {
        for (bad in listOf("", "{", "[1,]", "1 2", "{'a':1}", "[".repeat(100) + "]".repeat(100))) assertNull(Json.parse(bad), bad)
    }
}
