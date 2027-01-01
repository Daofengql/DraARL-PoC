package cn.silverdragon.draarl.poc.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceBindingParserTest {
    @Test
    fun normalizeApiBaseAppendsApiPath() {
        assertEquals("https://ptt.4l2.cn/api", DraarlDeviceApi.normalizeApiBase("https://ptt.4l2.cn"))
        assertEquals("https://ptt.4l2.cn/api", DraarlDeviceApi.normalizeApiBase("https://ptt.4l2.cn/api/"))
        assertEquals("http://10.0.0.2:9000/api", DraarlDeviceApi.normalizeApiBase("http://10.0.0.2:9000"))
    }

    @Test
    fun parsePreCheckHandlesAuthenticatedAndNeedBind() {
        val ok = DraarlDeviceApi.parsePreCheck(
            HttpResponse(200, """{"code":200,"data":{"status":"authenticated","call_sign":"BG5D11"}}""")
        )
        assertEquals(PreCheckResult.Authenticated("BG5D11"), ok)

        val need = DraarlDeviceApi.parsePreCheck(
            HttpResponse(200, """{"code":200,"data":{"status":"need_bind","message":"请绑定"}}""")
        )
        assertTrue(need is PreCheckResult.NeedBind)

        val limited = DraarlDeviceApi.parsePreCheck(
            HttpResponse(429, """{"code":429,"data":{"retry_after":12}}""", retryAfterHeaderSec = 15)
        )
        assertEquals(PreCheckResult.Retry("请求过于频繁", 15), limited)
    }

    @Test
    fun parseRequestCodeAndConfirmBindFlow() {
        val code = DraarlDeviceApi.parseRequestCode(
            HttpResponse(200, """{"code":200,"data":{"dynamic_code":"123456","expires_in":300,"bound":false,"poll_after":5}}""")
        )
        assertEquals(RequestCodeResult.Code("123456", 300, 5), code)

        val ready = DraarlDeviceApi.parseConfirmBind(
            HttpResponse(200, """{"code":200,"data":{"status":"ready","username":"alice","device_password":"secret","ssid":7,"dmr_id":12345}}""")
        )
        assertEquals(ConfirmBindResult.Ready("alice", "secret", 7, 12345), ready)

        val badSsid = DraarlDeviceApi.parseConfirmBind(
            HttpResponse(200, """{"code":200,"data":{"status":"ready","username":"alice","device_password":"secret","ssid":101,"dmr_id":0}}""")
        )
        assertTrue(badSsid is ConfirmBindResult.Retry)

        val expired = DraarlDeviceApi.parseConfirmBind(HttpResponse(404, """{"code":404}"""))
        assertEquals(ConfirmBindResult.Expired, expired)
    }

    @Test
    fun parseAccessPointsSortsByPriority() {
        val res = DraarlDeviceApi.parseAccessPoints(
            HttpResponse(
                200,
                """{"code":200,"data":{"items":[
                    {"id":"b","display_name":"Node B","udp_host":"b.example","udp_port":60050,"priority":200},
                    {"id":"a","display_name":"Node A","udp_host":"a.example","udp_port":60051,"priority":50}
                ]}}"""
            )
        )
        assertTrue(res is AccessPointResult.Found)
        val items = (res as AccessPointResult.Found).items
        assertEquals(2, items.size)
        assertEquals("a", items[0].id)
        assertEquals(60051, items[0].udpPort)
    }

    @Test
    fun parseSelfApiResponses() {
        val tok = DraarlDeviceApi.parseSelfToken(
            HttpResponse(200, """{"code":200,"data":{"access_token":"jwt123","expires_in":3600,"device_id":9,"callsign":"BG5POC","ssid":5,"group_id":1000}}""")
        )
        assertTrue(tok is SelfApiResult.Ok)
        assertEquals("jwt123", (tok as SelfApiResult.Ok).value.accessToken)
        assertEquals(SelfApiResult.Unsupported, DraarlDeviceApi.parseSelfToken(HttpResponse(404, "{}")))
        assertEquals(SelfApiResult.Unauthorized, DraarlDeviceApi.parseSelfStatus(HttpResponse(401, "{}")))

        val status = DraarlDeviceApi.parseSelfStatus(
            HttpResponse(200, """{"code":200,"data":{"device_id":9,"name":"D11","callsign":"BG5POC","ssid":5,"dev_model":5,"group_id":1000,"group_name":"全国综合群","disable_send":false,"disable_recv":false,"disable_self_switch":true}}""")
        )
        assertEquals("全国综合群", (status as SelfApiResult.Ok).value.groupName)
        assertTrue(status.value.disableSelfSwitch)

        val groups = DraarlDeviceApi.parseSelfGroups(
            HttpResponse(200, """{"code":200,"data":{"current_group_id":1000,"disable_self_switch":true,"total":2,"has_more":false,"items":[{"id":1000,"name":"全国综合群","type":1,"online_count":12,"is_current":true},{"id":2001,"name":"私群","type":2,"online_count":3,"is_current":false}]}}""")
        )
        val page = (groups as SelfApiResult.Ok).value
        assertEquals(1000, page.currentGroupId)
        assertTrue(page.disableSelfSwitch)
        assertEquals(2, page.items.size)
        assertTrue(!page.items[0].isPrivate && page.items[1].isPrivate)

        val switched = DraarlDeviceApi.parseSwitchSelfGroup(
            HttpResponse(200, """{"code":200,"data":{"device_id":9,"group_id":2001,"group_name":"私群"}}""")
        )
        assertEquals(2001 to "私群", (switched as SelfApiResult.Ok).value)

        val members = DraarlDeviceApi.parseSelfGroupMembers(
            HttpResponse(200, """{"code":200,"data":{"group_id":2001,"items":[{"callsign":"BG5POC","ssid":5,"name":"D11","dev_model":5,"is_self":true}]}}""")
        )
        assertEquals(1, (members as SelfApiResult.Ok).value.size)
        assertTrue(members.value[0].isSelf)
    }
}
