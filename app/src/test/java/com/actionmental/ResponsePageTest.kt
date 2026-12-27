package com.actionmental

import com.actionmental.core.http.ResponsePage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ResponsePageTest {

    /** 信封套信封、单元素数组、重复列、空列：一个真实物流接口的形状。 */
    private val tracking = """
        {"resultCode":"0","resultMsg":"操作成功","data":{"TrackInfo":{"Data":{"dataList":[
          {"outwaybillCode":"CY017780901DE","LatestStatus":"成功签收","Data":{"Destination":[
            {"Date":"2026-04-07 10:38:45","SourceId":15000221,"Details":"清关提货","StatusDescription":"清关提货","CountryName":null},
            {"Date":"2026-04-09 12:45:19","SourceId":15033191,"Details":"FR, Votre colis est livré.","StatusDescription":"FR, Votre colis est livré.","CountryName":""}
          ],"Result":"0"}}
        ],"Result":"0"}}}}
    """.trimIndent()

    @Test
    fun envelopeIsUnwrappedIntoConclusionAndTimeline() {
        val page = ResponsePage.of(ResponsePage.parse(tracking)!!)

        // 状态码排在后面；离列表近的、有内容的字段当结论
        assertEquals(2, page.lead)
        assertEquals(listOf("outwaybillCode", "LatestStatus"), page.facts.take(2).map { it.key })
        assertEquals(listOf("resultMsg", "Result", "resultCode"), page.facts.drop(2).map { it.key })

        val list = page.list!!
        assertEquals("Destination", list.key)
        assertTrue(list.timed)
        assertEquals(listOf("FR, Votre colis est livré.", "清关提货"), list.rows.map { it.title })
        assertEquals(listOf("Date", "SourceId"), list.rows.last().extras.map { it.key })
        assertEquals("outwaybillCode CY017780901DE\nLatestStatus 成功签收\nDestination × 2 · 04-09 12:45", page.summary())
    }

    @Test
    fun nonStructuredBodiesStayText() {
        assertNull(ResponsePage.parse("<html>ok</html>"))
        assertNull(ResponsePage.parse("42"))
        assertNull(ResponsePage.parse("{\"cut\": [1, 2"))
    }
}
