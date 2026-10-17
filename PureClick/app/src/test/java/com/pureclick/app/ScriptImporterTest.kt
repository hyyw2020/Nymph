package com.pureclick.app

import com.fasterxml.jackson.databind.ObjectMapper
import com.networknt.schema.JsonSchemaFactory
import com.networknt.schema.SpecVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptImporterTest {

    companion object {

        private const val SCHEMA_PATH = "schema/autoclicker-line.schema.json"

        private const val METADATA_LINE =
            """{"repeatCount":0,"pauseOnFail":false,"count":59,"minVerCode":2021000,"minVerName":"2.21.0","screenWidth":0,"screenHeight":0,"screenDpi":0,"lastSaveScreenWidth":1768,"lastSaveScreenHeight":800,"lastSaveScreenDpi":2.168750047683716,"savedVerCode":2028030,"savedVerName":"2.28.3","description":"测试脚本","delay":0,"delayUnit":0,"globalCallbacks":{}}"""

        private const val CLICK_LINE =
            """{"type":"点击","duration":50,"delay":1,"delayUnit":1,"repeatCount":1,"repeatDelayValue":1,"repeatDelayUnit":0,"fastRepeatMode":true,"condition":{"type":"image","checkBeforeDelay":true,"image":{"type":"image","imageData":{"data":"__BASE64__","imageWidth":48,"imageHeight":51,"imageLeft":1692,"imageTop":129,"screenWidth":1893,"screenHeight":960,"screenDpi":2.625},"limitArea":"87.8% 11% 93.8% 22%","searchMode":"color_2.21","minSimilarPercent":82,"codeVersion":"V1_7","imageScaleType":"tryAll"},"desc":"主页叉叉"},"desc":"主页叉叉","scriptCallbacks":{"afterConditionFail":{"type":"控制执行","delay":50,"delayUnit":0,"controlRunType":"waitDelay","jumpToPosition":"","ContinueParentExecute":false}},"posData":{"type":"location","x":"90.8%","y":"15.7%"},"highSpeedTap":true}"""

        private const val CONTAINER_LINE =
            """{"type":"运行多个动作","delay":20,"delayUnit":0,"repeatCount":1,"repeatDelayValue":100,"repeatDelayUnit":0,"fastRepeatMode":true,"desc":"按钮多功能","scriptCallbacks":{"beforeCondition":null},"scriptSet":[""" +
                CLICK_LINE + "," + CLICK_LINE + "]}"

        private const val CONTROL_LINE =
            """{"type":"控制执行","delay":50,"delayUnit":0,"controlRunType":"waitDelay","jumpToPosition":"","ContinueParentExecute":false}"""
    }

    private val mapper = ObjectMapper()
    private val schema = JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
        .getSchema(javaClass.classLoader!!.getResourceAsStream(SCHEMA_PATH))

    @Test
    fun schemaAcceptsKnownLines() {
        for (line in listOf(METADATA_LINE, CLICK_LINE, CONTAINER_LINE, CONTROL_LINE)) {
            val errors = schema.validate(mapper.readTree(line))
            assertTrue("schema rejected known line: $errors", errors.isEmpty())
        }
    }

    @Test
    fun schemaRejectsUnknownActionType() {
        val bad = """{"type":"完全未知的动作","posData":{"type":"location","x":"1%","y":"2%"}}"""
        assertTrue(schema.validate(mapper.readTree(bad)).isNotEmpty())
    }

    @Test
    fun schemaRejectsClickWithoutPosData() {
        val bad = """{"type":"点击","duration":50}"""
        assertTrue(schema.validate(mapper.readTree(bad)).isNotEmpty())
    }

    @Test
    fun importerParsesContainerWithNestedClicks() {
        val result = ScriptImporter.import(METADATA_LINE + "\n" + CONTAINER_LINE)
        assertNotNull(result)
        result!!
        assertEquals("", result.note)
        assertEquals("测试脚本", result.script.name)
        assertEquals(1768, result.script.refWidth)
        assertEquals(800, result.script.refHeight)
        assertEquals(2, result.script.actions.size)
        val a = result.script.actions[0]
        assertEquals(ActionType.TAP, a.type)
        assertEquals(90.8, a.xPct, 0.001)
        assertEquals(15.7, a.yPct, 0.001)
        assertEquals(50L, a.durationMs)
        assertEquals(1000L, a.delayAfterMs)
        assertEquals("__BASE64__", a.condImgData)
        assertEquals(87.8, a.condLeftPct, 0.001)
        assertEquals(11.0, a.condTopPct, 0.001)
        assertEquals(93.8, a.condRightPct, 0.001)
        assertEquals(22.0, a.condBottomPct, 0.001)
        assertEquals(82, a.condMinSimilar)
        assertEquals(2.625, a.condRefDpi, 0.0001)
        assertEquals(50L, a.condFailDelayMs)
        assertEquals(1020L, result.script.actions[1].delayAfterMs)
    }

    @Test
    fun importerRepairsTruncatedLine() {
        val full = METADATA_LINE + "\n" + CONTAINER_LINE
        val marker = "\"data\":\""
        val cutAt = full.lastIndexOf(marker) + marker.length + 6
        val truncated = full.substring(0, cutAt)
        val result = ScriptImporter.import(truncated)
        assertNotNull("importer should salvage truncated file", result)
        result!!
        assertTrue("note should mention truncation: " + result.note, result.note.contains("截断"))
        assertTrue("note should mention skipped step: " + result.note, result.note.contains("跳过"))
        assertEquals(1, result.script.actions.size)
        assertEquals(ActionType.TAP, result.script.actions[0].type)
        assertEquals("__BASE64__", result.script.actions[0].condImgData)
    }
}
