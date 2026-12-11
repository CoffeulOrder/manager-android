package com.ormo.manager.data

import com.google.gson.JsonParser
import com.ormo.manager.network.ApiClient
import com.ormo.manager.network.ApiException
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PickupHoldGatewayTest {
    @Test
    fun loadAndSaveUseTheSignedInStoreAndRoundTripTheSchedule() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val gateway = PickupHoldGateway(ApiClient(server.url("/")), storeId = { 12L })
            val monday = PickupHoldDay(1, "08:30", "18:00", "17:45", false)
            val tuesday = PickupHoldDay(2, null, null, null, true)
            val days = listOf(monday, tuesday)
            server.enqueue(success(minutes = 20, max = "null", days = "[]"))
            val current = gateway.load().getOrThrow()
            assertEquals(20, current.holdMinutes)
            assertNull(current.maxHoldMinutes)
            val load = server.takeRequest()
            assertEquals("GET", load.method)
            assertEquals("/api/v1/staff/stores/12/pickup-hold-settings", load.path)

            server.enqueue(success(minutes = 15, max = "15", days = """
                [{"dayOfWeek":1,"openTime":"08:30","closeTime":"18:00","lastOrderTime":"17:45","closed":false},
                 {"dayOfWeek":2,"closed":true}]
            """.trimIndent()))
            val saved = gateway.save(15, days).getOrThrow()
            assertEquals(PickupHoldSettings(15, 5, 15, days), saved)
            val patch = server.takeRequest()
            assertEquals("PATCH", patch.method)
            assertEquals(load.path, patch.path)
            val update = JsonParser.parseString(patch.body.readUtf8()).asJsonObject
            assertEquals(15, update.get("holdMinutes").asInt)
            assertEquals("17:45", update.getAsJsonArray("days")[0].asJsonObject.get("lastOrderTime").asString)
            assertTrue(update.getAsJsonArray("days")[1].asJsonObject.get("closed").asBoolean)
        }
    }

    @Test
    fun holidayIsReadAndSentOnlyWhenGiven() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val gateway = PickupHoldGateway(ApiClient(server.url("/")), storeId = { 12L })
            val holiday = PickupHoldDay(HOLIDAY_DAY_OF_WEEK, "10:00", "16:00", "15:00", false)
            server.enqueue(success(minutes = 20, max = "null", days = "[]", extra = ""","holidaySupported":true,"holiday":null"""))
            val unset = gateway.load().getOrThrow()
            assertTrue(unset.holidaySupported)
            assertNull(unset.holiday)
            server.takeRequest()

            val saved = ""","holidaySupported":true,
                "holiday":{"openTime":"10:00","closeTime":"16:00","lastOrderTime":"15:00","closed":false}"""
            server.enqueue(success(minutes = 15, max = "15", days = "[]", extra = saved))
            assertEquals(holiday, gateway.save(15, emptyList(), holiday).getOrThrow().holiday)
            val sent = JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject
            assertEquals("15:00", sent.getAsJsonObject("holiday").get("lastOrderTime").asString)
            assertFalse(sent.getAsJsonObject("holiday").has("dayOfWeek"))

            server.enqueue(success(minutes = 15, max = "15", days = "[]"))
            assertFalse(gateway.save(15, emptyList()).getOrThrow().holidaySupported)
            assertFalse(JsonParser.parseString(server.takeRequest().body.readUtf8()).asJsonObject.has("holiday"))
        }
    }

    @Test
    fun deniedUpdateKeepsTheServerError() = runBlocking {
        MockWebServer().use { server ->
            server.start()
            val gateway = PickupHoldGateway(ApiClient(server.url("/")), storeId = { 12L })
            server.enqueue(MockResponse().setResponseCode(403).setBody("""{"code":"AUTH_004","message":"권한 없음"}"""))
            val error = gateway.save(20, emptyList()).exceptionOrNull() as ApiException.Rejected
            assertEquals(403, error.httpStatus)
        }
    }

    private fun success(minutes: Int, max: String, days: String, extra: String = ""): MockResponse =
        MockResponse().setBody("""{"code":"SUCCESS","data":{"holdMinutes":$minutes,"minHoldMinutes":5,"maxHoldMinutes":$max,"days":$days$extra}}""")
}
